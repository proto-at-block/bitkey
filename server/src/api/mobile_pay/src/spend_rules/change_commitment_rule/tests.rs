use super::*;
use bdk_utils::bdk::{
    bitcoin::{
        absolute::LockTime,
        psbt::Output,
        secp256k1::{PublicKey, Scalar, Secp256k1},
        transaction::Version,
        Amount, ScriptBuf, Transaction, TxOut,
    },
    miniscript::Descriptor,
};
use crypto::chaincode_delegation::{
    change_commitment::{leaf_hash, node_hash},
    common::PROPRIETARY_KEY_SUBTYPE,
};
use serde::Deserialize;
use std::str::FromStr;
use time::OffsetDateTime;
use types::account::{bitcoin::Network, spending::ChangeCommitment as StoredCommitment};

#[derive(Deserialize)]
struct Fixture {
    range_start: u32,
    range_count: u32,
    base_public_keys: [String; 3],
    root: String,
    outputs: Vec<FixtureOutput>,
}
#[derive(Deserialize)]
struct FixtureOutput {
    index: u32,
    tweaks: [String; 3],
    witness_script: String,
    script_pubkey: String,
    proof: String,
}
fn fixtures() -> Vec<Fixture> {
    #[derive(Deserialize)]
    struct Fixtures {
        cases: Vec<Fixture>,
    }
    serde_json::from_str::<Fixtures>(include_str!(
        "../../../../../../../core/crypto/tests/fixtures/change_commitment.json"
    ))
    .unwrap()
    .cases
}
fn proof_key() -> ProprietaryKey {
    ProprietaryKey {
        prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
        subtype: PROPRIETARY_KEY_SUBTYPE_CHANGE_PROOF,
        key: vec![],
    }
}
fn tweak_key(pk: PublicKey) -> ProprietaryKey {
    ProprietaryKey {
        prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
        subtype: PROPRIETARY_KEY_SUBTYPE,
        key: pk.serialize().to_vec(),
    }
}
fn keyset(fixture: &Fixture) -> PrivateMultiSigSpendingKeyset {
    let [app, hw, server] = fixture
        .base_public_keys
        .each_ref()
        .map(|s| PublicKey::from_str(s).unwrap());
    let mut keyset = PrivateMultiSigSpendingKeyset::new(
        Network::BitcoinSignet,
        app,
        hw,
        server,
        "unused".into(),
        None,
    );
    keyset.change_commitment = Some(StoredCommitment {
        root: fixture.root.clone(),
        range_start: fixture.range_start,
        range_end: fixture.range_start + fixture.range_count,
        leaf_version: 1,
        registered_at: OffsetDateTime::UNIX_EPOCH,
    });
    keyset
}
fn psbt(fixture: &Fixture) -> Psbt {
    let keyset = keyset(fixture);
    let mut tx = Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: vec![],
        output: vec![],
    };
    let mut outputs = vec![];
    for o in &fixture.outputs {
        tx.output.push(TxOut {
            value: Amount::from_sat(1234),
            script_pubkey: ScriptBuf::from_bytes(hex::decode(&o.script_pubkey).unwrap()),
        });
        let mut output = Output {
            witness_script: Some(ScriptBuf::from_bytes(
                hex::decode(&o.witness_script).unwrap(),
            )),
            ..Default::default()
        };
        for (pk, tweak) in [keyset.app_pub, keyset.hardware_pub, keyset.server_pub]
            .iter()
            .zip(&o.tweaks)
        {
            output
                .proprietary
                .insert(tweak_key(*pk), hex::decode(tweak).unwrap());
        }
        output
            .proprietary
            .insert(proof_key(), hex::decode(&o.proof).unwrap());
        outputs.push(output);
    }
    let mut psbt = Psbt::from_unsigned_tx(tx).unwrap();
    psbt.outputs = outputs;
    psbt
}
fn run(keyset: &PrivateMultiSigSpendingKeyset, psbt: &Psbt) -> Result<(), SpendRuleCheckError> {
    ChangeCommitmentRule::new(keyset, true).check_transaction(psbt)
}
fn invalid(keyset: &PrivateMultiSigSpendingKeyset) -> SpendRuleCheckError {
    let c = keyset.change_commitment.as_ref().unwrap();
    SpendRuleCheckError::ChangeProofInvalid {
        range_start: c.range_start,
        range_end: c.range_end,
    }
}
fn rewrite_script(keyset: &PrivateMultiSigSpendingKeyset, psbt: &mut Psbt, index: usize) {
    let keys = [keyset.app_pub, keyset.hardware_pub, keyset.server_pub];
    let tweaked = keys
        .iter()
        .map(|k| {
            let bytes: [u8; 32] = psbt.outputs[index].proprietary[&tweak_key(*k)]
                .clone()
                .try_into()
                .unwrap();
            k.add_exp_tweak(&Secp256k1::new(), &Scalar::from_be_bytes(bytes).unwrap())
                .unwrap()
        })
        .collect();
    let desc = Descriptor::new_wsh_sortedmulti(2, tweaked).unwrap();
    psbt.unsigned_tx.output[index].script_pubkey = desc.script_pubkey();
    psbt.outputs[index].witness_script = Some(desc.script_code().unwrap());
}

#[test]
fn shared_vectors_all_outputs_singleton_unbalanced_and_global_m() {
    for fixture in fixtures() {
        let keyset = keyset(&fixture);
        let psbt = psbt(&fixture);
        let expected = if fixture
            .outputs
            .iter()
            .any(|output| output.index > MAX_CHANGE_INDEX)
        {
            Err(SpendRuleCheckError::ChangeIndexLimitExceeded {
                max_change_index: MAX_CHANGE_INDEX,
            })
        } else {
            Ok(())
        };
        assert_eq!(run(&keyset, &psbt), expected);
    }
}
#[test]
fn no_change_requires_enrollment_and_disabled_is_unchanged() {
    let fixture = fixtures().remove(0);
    let mut keyset = keyset(&fixture);
    keyset.change_commitment = None;
    let mut psbt = psbt(&fixture);
    psbt.outputs.clear();
    psbt.unsigned_tx.output.clear();
    assert_eq!(
        run(&keyset, &psbt),
        Err(SpendRuleCheckError::ChangeCommitmentRequired)
    );
    assert_eq!(
        ChangeCommitmentRule::new(&keyset, false).check_transaction(&psbt),
        Ok(())
    );
}
#[test]
fn rejects_missing_malformed_wrong_version_wrong_position_and_extra_proof_fields() {
    let fixture = fixtures().remove(0);
    let keyset = keyset(&fixture);
    let original = psbt(&fixture);
    let proof = original.outputs[0].proprietary[&proof_key()].clone();
    let mut wrong_position = proof.clone();
    wrong_position[1..5].copy_from_slice(&u32::MAX.to_le_bytes());
    let mut wrong_version = proof.clone();
    wrong_version[0] = 2;
    let mut trailing = proof.clone();
    trailing.push(0);
    for bad in [
        vec![],
        vec![1; 4],
        wrong_position,
        wrong_version,
        trailing,
        vec![1; 1029],
    ] {
        let mut psbt = original.clone();
        psbt.outputs[0].proprietary.insert(proof_key(), bad);
        assert_eq!(run(&keyset, &psbt), Err(invalid(&keyset)));
    }
    let mut psbt = original.clone();
    psbt.outputs[0].proprietary.remove(&proof_key());
    assert_eq!(run(&keyset, &psbt), Err(invalid(&keyset)));
    let mut psbt = original;
    let mut noncanonical = proof_key();
    noncanonical.key = vec![1];
    psbt.outputs[0].proprietary.insert(noncanonical, proof);
    assert_eq!(run(&keyset, &psbt), Err(invalid(&keyset)));
}
#[test]
fn rejects_changed_mixed_role_triples_even_with_matching_scripts() {
    let fixture = fixtures()
        .into_iter()
        .find(|f| f.outputs.len() > 1)
        .unwrap();
    let keyset = keyset(&fixture);
    for role in [keyset.app_pub, keyset.hardware_pub, keyset.server_pub] {
        let mut psbt = psbt(&fixture);
        let changed = psbt.outputs[1].proprietary[&tweak_key(role)].clone();
        psbt.outputs[0].proprietary.insert(tweak_key(role), changed);
        rewrite_script(&keyset, &mut psbt, 0);
        assert_eq!(run(&keyset, &psbt), Err(invalid(&keyset)));
    }
}
#[test]
fn verifies_all_outputs_not_just_first() {
    let fixture = fixtures()
        .into_iter()
        .find(|f| f.outputs.len() > 1)
        .unwrap();
    let keyset = keyset(&fixture);
    let mut psbt = psbt(&fixture);
    psbt.outputs
        .last_mut()
        .unwrap()
        .proprietary
        .remove(&proof_key());
    assert_eq!(run(&keyset, &psbt), Err(invalid(&keyset)));
}
#[test]
fn stale_roots_invalid_stored_metadata_and_changed_base_context_reject() {
    let fixture = fixtures().remove(0);
    let original = keyset(&fixture);
    let psbt = psbt(&fixture);
    for change in 0..6 {
        let mut keyset = original.clone();
        let c = keyset.change_commitment.as_mut().unwrap();
        match change {
            0 => c.root = "ff".repeat(32),
            1 => c.root = "invalid".into(),
            2 => c.leaf_version = 2,
            3 => c.range_end = c.range_start,
            4 => {
                c.range_start = u32::MAX;
                c.range_end = 0;
            }
            _ => {
                c.range_start = (1 << 31) - 1;
                c.range_end = (1 << 31) + 1;
            }
        }
        assert_eq!(run(&keyset, &psbt), Err(invalid(&keyset)));
    }
    // Swap app/hardware base-key roles: sortedmulti ownership is unchanged, but
    // the role-bound context and triple must no longer authenticate.
    let mut keyset = original;
    std::mem::swap(&mut keyset.app_pub, &mut keyset.hardware_pub);
    assert_eq!(run(&keyset, &psbt), Err(invalid(&keyset)));
}
#[test]
fn proof_is_not_an_ownership_shortcut_and_malformed_descriptors_still_error() {
    let fixture = fixtures().remove(0);
    let keyset = keyset(&fixture);
    for missing_witness in [false, true] {
        let mut psbt = psbt(&fixture);
        psbt.outputs.truncate(1);
        psbt.unsigned_tx.output.truncate(1);
        if missing_witness {
            psbt.outputs[0].witness_script = None;
        } else {
            psbt.unsigned_tx.output[0].script_pubkey = ScriptBuf::new();
        }
        assert_eq!(run(&keyset, &psbt), Ok(()));
        let wallet = ChaincodeDelegationCollaboratorWallet::new(
            keyset.server_pub,
            keyset.app_pub,
            keyset.hardware_pub,
        );
        let ccd = wallet.chaincode_delegation_psbt(&psbt).unwrap();
        assert_eq!(wallet.get_outflow_for_psbt(&ccd).unwrap(), 1234);
        assert_eq!(wallet.get_change_for_psbt(&ccd).unwrap(), 0);
    }
    for bad in [vec![0; 31], vec![255; 32]] {
        let mut psbt = psbt(&fixture);
        psbt.outputs[0]
            .proprietary
            .insert(tweak_key(keyset.app_pub), bad);
        assert!(matches!(
            run(&keyset, &psbt),
            Err(SpendRuleCheckError::CouldNotFetchSpendAmount(_))
        ));
    }
}
#[test]
fn replacement_root_cannot_raise_global_inclusive_ceiling() {
    let fixture = fixtures().remove(0);
    let mut keyset = keyset(&fixture);
    let mut psbt = psbt(&fixture);
    psbt.outputs.truncate(1);
    psbt.unsigned_tx.output.truncate(1);
    let wallet = ChaincodeDelegationCollaboratorWallet::new(
        keyset.server_pub,
        keyset.app_pub,
        keyset.hardware_pub,
    );
    let triple = wallet.change_output_tweaks(&psbt, 0).unwrap().unwrap();
    let leaf = leaf_hash(
        &keyset_context(&[keyset.app_pub, keyset.hardware_pub, keyset.server_pub]),
        &triple,
    );
    for root in [leaf, node_hash(&leaf, &leaf)] {
        let singleton = root == leaf;
        for index in [MAX_CHANGE_INDEX, MAX_CHANGE_INDEX + 1] {
            let c = keyset.change_commitment.as_mut().unwrap();
            c.root = hex::encode(root);
            c.range_start = index;
            c.range_end = index + if singleton { 1 } else { 2 };
            let mut proof = vec![1, 0, 0, 0, 0];
            if !singleton {
                proof.extend(leaf);
            }
            psbt.outputs[0].proprietary.insert(proof_key(), proof);
            let expected = if index == MAX_CHANGE_INDEX {
                Ok(())
            } else {
                Err(SpendRuleCheckError::ChangeIndexLimitExceeded {
                    max_change_index: MAX_CHANGE_INDEX,
                })
            };
            assert_eq!(run(&keyset, &psbt), expected);
        }
    }
}

#[test]
fn windows_above_old_cap_and_full_protocol_domain_verify_with_bounded_proofs() {
    let fixture = fixtures().remove(0);
    let mut keyset = keyset(&fixture);
    let mut psbt = psbt(&fixture);
    psbt.outputs.truncate(1);
    psbt.unsigned_tx.output.truncate(1);
    let wallet = ChaincodeDelegationCollaboratorWallet::new(
        keyset.server_pub,
        keyset.app_pub,
        keyset.hardware_pub,
    );
    let triple = wallet.change_output_tweaks(&psbt, 0).unwrap().unwrap();
    let leaf = leaf_hash(
        &keyset_context(&[keyset.app_pub, keyset.hardware_pub, keyset.server_pub]),
        &triple,
    );
    // Synthetic repeated leaves produce valid membership paths without allocating
    // a tree. This exercises the bounded server work for 8192 and 2^31 leaves.
    for depth in [13, 31] {
        let mut root = leaf;
        let mut proof = vec![1, 0, 0, 0, 0];
        for _ in 0..depth {
            proof.extend(root);
            root = node_hash(&root, &root);
        }
        let c = keyset.change_commitment.as_mut().unwrap();
        c.root = hex::encode(root);
        c.range_start = 0;
        c.range_end = 1 << depth;
        psbt.outputs[0]
            .proprietary
            .insert(proof_key(), proof.clone());
        assert_eq!(run(&keyset, &psbt), Ok(()));
        proof.extend([0; 32]);
        psbt.outputs[0].proprietary.insert(proof_key(), proof);
        assert_eq!(run(&keyset, &psbt), Err(invalid(&keyset)));
    }
}
