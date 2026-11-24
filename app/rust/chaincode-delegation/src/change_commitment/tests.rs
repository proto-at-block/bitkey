use super::*;
use bitcoin::{
    absolute,
    bip32::{DerivationPath, Fingerprint},
    transaction, Amount, ScriptBuf, Transaction, TxOut,
};
use miniscript::descriptor::{DescriptorXKey, Wildcard};
use serde_json::Value;

fn fixtures() -> Vec<Value> {
    serde_json::from_str::<Value>(include_str!(
        "../../../../../core/crypto/tests/fixtures/change_commitment.json"
    ))
    .unwrap()["cases"]
        .as_array()
        .unwrap()
        .clone()
}
fn bytes(value: &str) -> Vec<u8> {
    value
        .as_bytes()
        .chunks_exact(2)
        .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
        .collect()
}
fn number(fixture: &Value, field: &str) -> u32 {
    fixture[field].as_u64().unwrap().try_into().unwrap()
}
fn text<'a>(fixture: &'a Value, field: &str) -> &'a str {
    fixture[field].as_str().unwrap()
}
fn setup(fixture: &Value) -> (ChangeCommitmentKeyset, ChangeCommitmentState, Psbt) {
    let bases: Vec<Xpub> = fixture["base_xpubs"]
        .as_array()
        .unwrap()
        .iter()
        .map(|xpub| Xpub::decode(&bytes(xpub.as_str().unwrap())).unwrap())
        .collect();
    let origin = |role: usize| {
        let coin = number(fixture, "coin_type");
        let account = if role == 1 {
            number(fixture, "hardware_account")
        } else {
            0
        };
        DerivationPath::from(vec![
            ChildNumber::Hardened { index: 84 },
            ChildNumber::Hardened { index: coin },
            ChildNumber::Hardened { index: account },
        ])
    };
    let dpub = |role: usize| {
        DescriptorPublicKey::XPub(DescriptorXKey {
            origin: Some((Fingerprint::from([role as u8 + 1; 4]), origin(role))),
            xkey: bases[role],
            derivation_path: DerivationPath::default(),
            wildcard: Wildcard::Unhardened,
        })
    };
    let keyset = ChangeCommitmentKeyset {
        keyset_id: "test-keyset".into(),
        app_account_dpub: dpub(0),
        hw_dpub: dpub(1),
        server_root_xpub: bases[2],
    };
    let state = ChangeCommitmentState {
        root: text(fixture, "root").into(),
        window: ChangeCommitmentWindow {
            range_start: number(fixture, "range_start"),
            range_end: number(fixture, "range_start") + number(fixture, "range_count"),
            leaf_version: 1,
            max_window: number(fixture, "range_count"),
        },
    };
    let outputs = fixture["outputs"].as_array().unwrap();
    let transaction = Transaction {
        version: transaction::Version::TWO,
        lock_time: absolute::LockTime::ZERO,
        input: vec![],
        output: outputs
            .iter()
            .map(|output| TxOut {
                value: Amount::from_sat(1000),
                script_pubkey: ScriptBuf::from_bytes(bytes(text(output, "script_pubkey"))),
            })
            .collect(),
    };
    let mut psbt = Psbt::from_unsigned_tx(transaction).unwrap();
    for (output, expected) in psbt.outputs.iter_mut().zip(outputs) {
        output.witness_script = Some(ScriptBuf::from_bytes(bytes(text(
            expected,
            "witness_script",
        ))));
        let index = number(expected, "index");
        for role in 0..3 {
            let tweak = bytes(expected["tweaks"][role].as_str().unwrap());
            let scalar = Scalar::from_be_bytes(tweak.clone().try_into().unwrap()).unwrap();
            let final_key = bases[role]
                .public_key
                .add_exp_tweak(&Secp256k1::new(), &scalar)
                .unwrap();
            let (fingerprint, prefix) = if role == 2 {
                (
                    bases[role].fingerprint(),
                    crate::get_account_path(if bases[role].network.is_mainnet() {
                        bitcoin::Network::Bitcoin
                    } else {
                        bitcoin::Network::Testnet
                    }),
                )
            } else {
                (Fingerprint::from([role as u8 + 1; 4]), origin(role))
            };
            output.bip32_derivation.insert(
                final_key,
                (
                    fingerprint,
                    prefix.extend([
                        ChildNumber::Normal { index: 1 },
                        ChildNumber::Normal { index },
                    ]),
                ),
            );
            output.proprietary.insert(
                ProprietaryKey {
                    prefix: b"CCDT".to_vec(),
                    subtype: 0,
                    key: bases[role].public_key.serialize().to_vec(),
                },
                tweak,
            );
        }
    }
    (keyset, state, psbt)
}

fn mainnet_app_dprv() -> miniscript::descriptor::DescriptorSecretKey {
    let secp = Secp256k1::new();
    let account: DerivationPath = vec![
        ChildNumber::Hardened { index: 84 },
        ChildNumber::Hardened { index: 0 },
        ChildNumber::Hardened { index: 0 },
    ]
    .into();
    let root = bitcoin::bip32::Xpriv::new_master(bitcoin::Network::Bitcoin, &[3; 32]).unwrap();
    miniscript::descriptor::DescriptorSecretKey::XPrv(DescriptorXKey {
        origin: Some((Fingerprint::from([1; 4]), account.clone())),
        xkey: root.derive_priv(&secp, &account).unwrap(),
        derivation_path: DerivationPath::default(),
        wildcard: Wildcard::Unhardened,
    })
}

fn with_external_recipient(mut psbt: Psbt) -> Psbt {
    psbt.outputs.push(Default::default());
    psbt.unsigned_tx.output.push(TxOut {
        value: Amount::from_sat(1000),
        script_pubkey: ScriptBuf::from_bytes(bytes(
            "00140909090909090909090909090909090909090909",
        )),
    });
    psbt
}

#[test]
fn all_shared_fixtures_match_roots_and_final_serialized_proofs() {
    for fixture in fixtures() {
        let (keyset, state, psbt) = setup(&fixture);
        let cache = ChangeCommitmentCache::new();
        assert_eq!(
            cache.root(keyset.clone(), state.window.clone()).unwrap(),
            state.root
        );
        let original_tweaks: Vec<_> = psbt.outputs.iter().map(|o| o.proprietary.clone()).collect();
        let proved = cache.psbt_with_proofs(psbt, keyset, state).unwrap();
        let roundtrip = Psbt::deserialize(&proved.serialize()).unwrap();
        for ((output, expected), tweaks) in roundtrip
            .outputs
            .iter()
            .zip(fixture["outputs"].as_array().unwrap())
            .zip(original_tweaks)
        {
            assert_eq!(
                hex(&output.proprietary[&proof_key()]),
                text(expected, "proof"),
                "{}",
                text(&fixture, "name")
            );
            let mut final_map = output.proprietary.clone();
            final_map.remove(&proof_key());
            assert_eq!(final_map, tweaks);
        }
    }
}

#[test]
fn uses_derivation_index_not_output_order_and_removes_stale_proofs() {
    let fixture = &fixtures()[1];
    let (keyset, state, mut psbt) = setup(fixture);
    psbt.outputs.reverse();
    psbt.unsigned_tx.output.reverse();
    // An ordinary external recipient can occur anywhere and must not keep an old proof.
    psbt.outputs.insert(2, Default::default());
    psbt.unsigned_tx.output.insert(
        2,
        TxOut {
            value: Amount::from_sat(99),
            script_pubkey: ScriptBuf::new(),
        },
    );
    for output in &mut psbt.outputs {
        output.proprietary.insert(proof_key(), vec![99]);
        let mut malformed_key = proof_key();
        malformed_key.key.push(42);
        output.proprietary.insert(malformed_key, vec![99]);
    }
    let proved = ChangeCommitmentCache::new()
        .psbt_with_proofs(psbt, keyset, state)
        .unwrap();
    assert!(proved.outputs[2].proprietary.is_empty());
    let expected = fixture["outputs"].as_array().unwrap().iter().rev();
    for (output, expected) in proved
        .outputs
        .iter()
        .enumerate()
        .filter(|(i, _)| *i != 2)
        .map(|(_, o)| o)
        .zip(expected)
    {
        assert_eq!(
            hex(&output.proprietary[&proof_key()]),
            text(expected, "proof")
        );
        assert_eq!(output.proprietary.len(), 4);
    }
}

#[test]
fn cache_loss_rebuilds_and_replacement_or_key_changes_cannot_reuse_a_root() {
    let fixtures = fixtures();
    let (keyset, state, psbt) = setup(&fixtures[1]);
    let cache = ChangeCommitmentCache::new();
    let first = cache
        .psbt_with_proofs(psbt.clone(), keyset.clone(), state.clone())
        .unwrap();
    cache.clear();
    assert_eq!(
        cache
            .psbt_with_proofs(psbt.clone(), keyset.clone(), state.clone())
            .unwrap(),
        first
    );
    let mut stale = state.clone();
    stale.root = "00".repeat(32);
    assert_eq!(
        cache
            .psbt_with_proofs(first.clone(), keyset.clone(), stale)
            .unwrap_err(),
        AppChangeCommitmentError::RootMismatch
    );
    assert!(cache.entry.lock().unwrap().is_none());
    let mut changed_keys = keyset.clone();
    changed_keys.server_root_xpub.chain_code = [7; 32].into();
    assert_eq!(
        cache
            .psbt_with_proofs(first, changed_keys, state.clone())
            .unwrap_err(),
        AppChangeCommitmentError::RootMismatch
    );
    let (replacement_keyset, replacement, replacement_psbt) = setup(&fixtures[0]);
    let replaced = cache
        .psbt_with_proofs(replacement_psbt, replacement_keyset, replacement)
        .unwrap();
    assert_ne!(
        replaced.outputs[0].proprietary[&proof_key()],
        psbt.outputs[0]
            .proprietary
            .get(&proof_key())
            .cloned()
            .unwrap_or_default()
    );
    assert!(cache.psbt_with_proofs(psbt, keyset, state).is_ok());
}

#[test]
fn invalid_and_out_of_window_states_are_typed() {
    let (keyset, state, psbt) = setup(&fixtures()[1]);
    let cache = ChangeCommitmentCache::new();
    for (start, end, version, limit) in [
        (9, 7, 1, 5),
        (7, 7, 1, 5),
        (0, u32::MAX, 1, u32::MAX),
        (0, 6, 1, 5),
        (7, 12, 2, 5),
    ] {
        let window = ChangeCommitmentWindow {
            range_start: start,
            range_end: end,
            leaf_version: version,
            max_window: limit,
        };
        assert!(matches!(
            cache.root(keyset.clone(), window),
            Err(AppChangeCommitmentError::InvalidState { .. })
        ));
    }
    // Both excluded boundaries, against valid independently computed roots.
    for (start, end, failing_index) in [(8, 13, 7), (2, 7, 7)] {
        let mut narrowed = state.clone();
        narrowed.window.range_start = start;
        narrowed.window.range_end = end;
        narrowed.root = cache.root(keyset.clone(), narrowed.window.clone()).unwrap();
        assert_eq!(
            cache
                .psbt_with_proofs(psbt.clone(), keyset.clone(), narrowed)
                .unwrap_err(),
            AppChangeCommitmentError::OutOfWindow {
                index: failing_index,
                range_start: start,
                range_end: end
            }
        );
    }
}

#[test]
fn rejects_final_tweak_changes_mixed_indices_and_script_changes() {
    let (keyset, state, psbt) = setup(&fixtures()[1]);
    let check = |altered| {
        assert!(matches!(
            ChangeCommitmentCache::new().psbt_with_proofs(
                altered,
                keyset.clone(),
                state.clone()
            ),
            Err(AppChangeCommitmentError::InvalidOutput { .. })
        ))
    };
    let mut altered = psbt.clone();
    let first = altered.outputs[0]
        .proprietary
        .keys()
        .next()
        .unwrap()
        .clone();
    altered.outputs[0].proprietary.get_mut(&first).unwrap()[0] ^= 1;
    check(altered);
    let mut altered = psbt.clone();
    let first = altered.outputs[0]
        .proprietary
        .keys()
        .next()
        .unwrap()
        .clone();
    altered.outputs[0]
        .proprietary
        .insert(first.clone(), psbt.outputs[1].proprietary[&first].clone());
    check(altered);
    let mut altered = psbt.clone();
    altered.unsigned_tx.output[0].script_pubkey = ScriptBuf::new();
    check(altered);
    let mut altered = psbt.clone();
    altered.outputs[0].witness_script = None;
    check(altered);
    let mut altered = psbt.clone();
    altered.outputs[0]
        .bip32_derivation
        .values_mut()
        .next()
        .unwrap()
        .1 = vec![
        ChildNumber::Normal { index: 1 },
        ChildNumber::Normal { index: 8 },
    ]
    .into();
    check(altered);
    let mut altered = psbt.clone();
    let first = *altered.outputs[0].bip32_derivation.keys().next().unwrap();
    altered.outputs[0].bip32_derivation.remove(&first);
    check(altered);
}

#[test]
fn rejects_unindexed_wallet_outputs_before_and_after_tweak_regeneration() {
    let (keyset, state, psbt) = setup(&fixtures()[1]);
    let psbt = with_external_recipient(psbt);
    let cache = ChangeCommitmentCache::new();
    let proved = cache
        .psbt_with_proofs(psbt, keyset.clone(), state.clone())
        .unwrap();
    for mutation in ["missing", "foreign", "receive"] {
        let mut altered = proved.clone();
        let output = &mut altered.outputs[0];
        match mutation {
            "missing" => output.bip32_derivation.clear(),
            "foreign" => {
                for (fingerprint, _) in output.bip32_derivation.values_mut() {
                    *fingerprint = Fingerprint::from([9; 4]);
                }
            }
            "receive" => {
                for (_, path) in output.bip32_derivation.values_mut() {
                    let mut children = path.as_ref().to_vec();
                    let branch = children.len() - 2;
                    children[branch] = ChildNumber::Normal { index: 0 };
                    *path = children.into();
                }
            }
            _ => unreachable!(),
        }
        assert!(
            matches!(
                cache.psbt_with_proofs(altered.clone(), keyset.clone(), state.clone()),
                Err(AppChangeCommitmentError::InvalidOutput { .. })
            ),
            "{mutation} output derivations must not suppress a required proof"
        );

        // Exercise the same tweak-then-proof order as the Kotlin service. Missing derivations
        // survive tweak regeneration; foreign/misleading ones must fail at that earlier step.
        let rebuilt = crate::psbt_with_tweaks(
            altered,
            mainnet_app_dprv(),
            keyset.server_root_xpub,
            keyset.hw_dpub.clone(),
        );
        match mutation {
            "missing" => assert!(matches!(
                cache.psbt_with_proofs(rebuilt.unwrap(), keyset.clone(), state.clone()),
                Err(AppChangeCommitmentError::InvalidOutput { .. })
            )),
            "foreign" => assert!(matches!(
                rebuilt,
                Err(crypto::chaincode_delegation::ChaincodeDelegationError::UnknownKey { .. })
            )),
            "receive" => assert!(matches!(
                rebuilt,
                Err(crypto::chaincode_delegation::ChaincodeDelegationError::KeyMismatch { .. })
            )),
            _ => unreachable!(),
        }
    }
}

#[test]
fn rejects_unindexed_witness_outputs_with_invalid_tweaks() {
    let (keyset, state, psbt) = setup(&fixtures()[1]);
    let psbt = with_external_recipient(psbt);
    let miniscript::descriptor::DescriptorSecretKey::XPrv(app) = mainnet_app_dprv() else {
        unreachable!();
    };
    let app_pub = Xpub::from_priv(&Secp256k1::new(), &app.xkey).public_key;
    let app_tweak_key = ProprietaryKey {
        prefix: b"CCDT".to_vec(),
        subtype: 0,
        key: app_pub.serialize().to_vec(),
    };
    for mutation in ["missing", "short", "out_of_range", "infinity"] {
        let mut altered = psbt.clone();
        let output = &mut altered.outputs[0];
        output.bip32_derivation.clear();
        match mutation {
            "missing" => {
                output.proprietary.remove(&app_tweak_key);
            }
            "short" => {
                output.proprietary.insert(app_tweak_key.clone(), vec![1; 31]);
            }
            "out_of_range" => {
                output.proprietary.insert(app_tweak_key.clone(), vec![0xff; 32]);
            }
            "infinity" => {
                output.proprietary.insert(
                    app_tweak_key.clone(),
                    app.xkey.private_key.negate().secret_bytes().to_vec(),
                );
            }
            _ => unreachable!(),
        }
        let cache = ChangeCommitmentCache::new();
        assert!(matches!(
            cache.psbt_with_proofs(altered.clone(), keyset.clone(), state.clone()),
            Err(AppChangeCommitmentError::InvalidOutput { .. })
        ));
        let rebuilt = crate::psbt_with_tweaks(
            altered,
            mainnet_app_dprv(),
            keyset.server_root_xpub,
            keyset.hw_dpub.clone(),
        )
        .unwrap();
        assert!(matches!(
            cache.psbt_with_proofs(rebuilt, keyset.clone(), state.clone()),
            Err(AppChangeCommitmentError::InvalidOutput { .. })
        ));
    }
}

#[test]
fn preserves_external_outputs_when_derivations_are_absent() {
    let (keyset, state, psbt) = setup(&fixtures()[1]);
    for has_witness in [true, false] {
        let mut psbt = with_external_recipient(psbt.clone());
        // Complete tweaks and a witness script do not classify a different SPK as change.
        // Without a witness script, even malformed tweak metadata remains outflow.
        let mut recipient_metadata = psbt.outputs[0].clone();
        recipient_metadata.bip32_derivation.clear();
        if !has_witness {
            recipient_metadata.witness_script = None;
            recipient_metadata
                .proprietary
                .values_mut()
                .next()
                .unwrap()
                .clear();
        }
        recipient_metadata.proprietary.insert(proof_key(), vec![99]);
        *psbt.outputs.last_mut().unwrap() = recipient_metadata.clone();
        let rebuilt = crate::psbt_with_tweaks(
            psbt,
            mainnet_app_dprv(),
            keyset.server_root_xpub,
            keyset.hw_dpub.clone(),
        )
        .unwrap();
        let proved = ChangeCommitmentCache::new()
            .psbt_with_proofs(rebuilt, keyset.clone(), state.clone())
            .unwrap();
        recipient_metadata.proprietary.remove(&proof_key());
        assert_eq!(proved.outputs.last().unwrap(), &recipient_metadata);
        assert!(proved.outputs[..proved.outputs.len() - 1]
            .iter()
            .all(|output| output.proprietary.contains_key(&proof_key())));
    }
}

#[test]
fn recalculating_tweaks_invalidates_proofs_for_fee_bumps() {
    let (keyset, state, psbt) = setup(&fixtures()[0]);
    let proved = ChangeCommitmentCache::new()
        .psbt_with_proofs(psbt, keyset.clone(), state)
        .unwrap();
    // Public tweak preparation used by rebuilt/fee-bumped PSBTs must drop the previous proof.
    let rebuilt = crate::psbt_with_tweaks(
        proved.clone(),
        mainnet_app_dprv(),
        keyset.server_root_xpub,
        keyset.hw_dpub,
    )
    .unwrap();
    assert_eq!(rebuilt.unsigned_tx, proved.unsigned_tx);
    for (output, original) in rebuilt.outputs.iter().zip(&proved.outputs) {
        assert!(!output.proprietary.contains_key(&proof_key()));
        let mut original_tweaks = original.proprietary.clone();
        original_tweaks.remove(&proof_key());
        assert_eq!(output.proprietary, original_tweaks);
    }
}

#[test]
fn inspects_all_actual_indices_without_a_tree_or_mutating_the_psbt() {
    for fixture in fixtures() {
        let (keyset, _, psbt) = setup(&fixture);
        let expected: Vec<u32> = fixture["outputs"].as_array().unwrap().iter()
            .map(|output| number(output, "index")).collect();
        let mut psbt = with_external_recipient(psbt);
        psbt.outputs[0].proprietary.insert(proof_key(), vec![99]);
        assert_eq!(ChangeCommitmentCache::new().change_indices(psbt.clone(), keyset).unwrap(), expected);
        assert_eq!(psbt.outputs[0].proprietary[&proof_key()], vec![99]);
    }
}

#[test]
fn output_inspection_rejects_missing_origins_wrong_scripts_and_final_tweaks() {
    let (keyset, _, psbt) = setup(&fixtures()[0]);
    for mutation in 0..3 {
        let mut invalid = psbt.clone();
        match mutation {
            0 => invalid.outputs[0].bip32_derivation.clear(),
            1 => invalid.unsigned_tx.output[0].script_pubkey = ScriptBuf::new(),
            _ => { invalid.outputs[0].proprietary.values_mut().next().unwrap()[0] ^= 1; }
        }
        assert!(matches!(ChangeCommitmentCache::new().change_indices(invalid, keyset.clone()),
            Err(AppChangeCommitmentError::InvalidOutput { .. })));
    }
}
