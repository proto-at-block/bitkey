//! App encoder -> authenticated registration -> persisted metadata -> server signing strategy.
//! The WSM HTTP sentinel deliberately fails: these tests prove policy ordering and exact request
//! bytes, not a hardware signature, a valid broadcast transaction, or live WSM acceptance.
use super::*;
use account::service::{tests::default_electrum_rpc_uris, FetchAndUpdateSpendingLimitInput};
use bdk_utils::bdk::{
    bitcoin::{
        absolute::LockTime,
        bip32::{ChildNumber, DerivationPath, Fingerprint, Xpub},
        psbt::{raw::ProprietaryKey, Output, Psbt},
        secp256k1::{PublicKey, Secp256k1},
        transaction::Version,
        Amount, OutPoint, ScriptBuf, Transaction, TxIn, TxOut,
    },
    miniscript::{
        descriptor::{DescriptorXKey, Wildcard},
        Descriptor, DescriptorPublicKey,
    },
};
use chaincode_delegation::change_commitment::{
    ChangeCommitmentCache, ChangeCommitmentKeyset, ChangeCommitmentState, ChangeCommitmentWindow,
};
use crypto::chaincode_delegation::{
    change_commitment::ChangeTweakDerivation, HwAccountLevelDescriptorPublicKeys, Keyset,
    XpubWithOrigin,
};
use database::ddb::{DatabaseObject, Repository};
use httpmock::MockServer;
use mobile_pay::{
    change_commitment::{EnforcementMode, ENFORCEMENT_FLAG},
    error::SigningError,
    routes::{Config, SignTransactionData},
    signing_processor::SigningProcessor,
    signing_strategies::SigningStrategyFactory,
    spend_rules::errors::SpendRuleCheckError,
};
use std::{collections::HashMap, sync::Arc};
use types::account::{
    money::Money,
    spend_limit::SpendingLimit,
    spending::{ChangeCommitment, SpendingKeyset, MAX_CHANGE_INDEX},
};
use types::currencies::CurrencyCode::USD;
use wsm_rust_client::WsmClient;

fn proof_key() -> ProprietaryKey {
    ProprietaryKey {
        prefix: b"CCDT".to_vec(),
        subtype: 1,
        key: vec![],
    }
}
fn tweak_key(key: PublicKey) -> ProprietaryKey {
    ProprietaryKey {
        prefix: b"CCDT".to_vec(),
        subtype: 0,
        key: key.serialize().to_vec(),
    }
}

/// Use the independently generated vectors already consumed by core, app and firmware tests.
struct Vector {
    value: Value,
    bases: [Xpub; 3],
}
impl Vector {
    fn all() -> Vec<Self> {
        let fixtures: Value = serde_json::from_str(include_str!(
            "../../../../../../../core/crypto/tests/fixtures/change_commitment.json"
        ))
        .unwrap();
        fixtures["cases"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| Self {
                value: v.clone(),
                bases: std::array::from_fn(|i| {
                    Xpub::decode(&hex::decode(v["base_xpubs"][i].as_str().unwrap()).unwrap())
                        .unwrap()
                }),
            })
            .collect()
    }
    fn n(&self, field: &str) -> u32 {
        self.value[field].as_u64().unwrap().try_into().unwrap()
    }
    fn origin(&self, role: usize) -> (Fingerprint, DerivationPath) {
        if role == 2 {
            (
                self.bases[2].fingerprint(),
                vec![
                    ChildNumber::Normal { index: 84 },
                    ChildNumber::Normal {
                        index: self.n("coin_type"),
                    },
                    ChildNumber::Normal { index: 0 },
                ]
                .into(),
            )
        } else {
            (
                Fingerprint::from([role as u8 + 1; 4]),
                vec![
                    ChildNumber::Hardened { index: 84 },
                    ChildNumber::Hardened {
                        index: self.n("coin_type"),
                    },
                    ChildNumber::Hardened {
                        index: if role == 1 {
                            self.n("hardware_account")
                        } else {
                            0
                        },
                    },
                ]
                .into(),
            )
        }
    }
    fn app_keyset(&self, id: &KeysetId) -> ChangeCommitmentKeyset {
        let dpub = |role| {
            DescriptorPublicKey::XPub(DescriptorXKey {
                origin: Some(self.origin(role)),
                xkey: self.bases[role],
                derivation_path: DerivationPath::default(),
                wildcard: Wildcard::Unhardened,
            })
        };
        ChangeCommitmentKeyset {
            keyset_id: id.to_string(),
            app_account_dpub: dpub(0),
            hw_dpub: dpub(1),
            server_root_xpub: self.bases[2],
        }
    }
    fn derivation(&self) -> ChangeTweakDerivation {
        ChangeTweakDerivation::new(
            &Secp256k1::new(),
            &Keyset {
                app_account_xpub_with_origin: XpubWithOrigin {
                    xpub: self.bases[0],
                    fingerprint: self.origin(0).0,
                },
                hw_descriptor_public_keys: HwAccountLevelDescriptorPublicKeys::new(
                    self.origin(1).0,
                    self.bases[1],
                ),
                server_root_xpub: self.bases[2],
            },
        )
        .unwrap()
    }
    fn unsigned(&self, indices: &[u32]) -> Psbt {
        let mut tx = Transaction {
            version: Version::TWO,
            lock_time: LockTime::ZERO,
            input: vec![],
            output: vec![],
        };
        let mut outputs = vec![];
        for index in indices {
            let tweaks = self.derivation().tweaks(*index).unwrap();
            let keys: Vec<_> = self
                .bases
                .iter()
                .zip(tweaks)
                .map(|(base, tweak)| {
                    base.public_key
                        .add_exp_tweak(&Secp256k1::new(), &tweak)
                        .unwrap()
                })
                .collect();
            let desc = Descriptor::new_wsh_sortedmulti(2, keys.clone()).unwrap();
            tx.output.push(TxOut {
                value: Amount::from_sat(1000),
                script_pubkey: desc.script_pubkey(),
            });
            let mut output = Output {
                witness_script: Some(desc.script_code().unwrap()),
                ..Default::default()
            };
            for role in 0..3 {
                let (fp, prefix) = self.origin(role);
                output.bip32_derivation.insert(
                    keys[role],
                    (
                        fp,
                        prefix.extend([
                            ChildNumber::Normal { index: 1 },
                            ChildNumber::Normal { index: *index },
                        ]),
                    ),
                );
                output.proprietary.insert(
                    tweak_key(self.bases[role].public_key),
                    tweaks[role].to_be_bytes().to_vec(),
                );
            }
            outputs.push(output);
        }
        // An ordinary external recipient keeps this from being a self-transfer.
        tx.output.push(TxOut {
            value: Amount::from_sat(1000),
            script_pubkey: ScriptBuf::from_bytes(
                hex::decode("00140909090909090909090909090909090909090909").unwrap(),
            ),
        });
        outputs.push(Output::default());
        // Synthetic owned funding keeps input-ownership rules in the exercised path. The WSM
        // sentinel never signs it and no transaction is broadcast or submitted to a chain.
        let funding = indices.first().map(|_| {
            let mut prevout = tx.output[0].clone();
            prevout.value = Amount::from_sat(100_000);
            let funding = Transaction {
                version: Version::TWO,
                lock_time: LockTime::ZERO,
                input: vec![TxIn::default()],
                output: vec![prevout],
            };
            tx.input.push(TxIn {
                previous_output: OutPoint {
                    txid: funding.compute_txid(),
                    vout: 0,
                },
                ..Default::default()
            });
            funding
        });
        let mut psbt = Psbt::from_unsigned_tx(tx).unwrap();
        if let Some(funding) = funding {
            psbt.inputs[0].witness_utxo = Some(funding.output[0].clone());
            psbt.inputs[0].non_witness_utxo = Some(funding);
            psbt.inputs[0].witness_script = outputs[0].witness_script.clone();
            psbt.inputs[0].bip32_derivation = outputs[0].bip32_derivation.clone();
            psbt.inputs[0].proprietary = outputs[0].proprietary.clone();
        }
        psbt.outputs = outputs;
        psbt
    }
    fn state(&self, id: &KeysetId, start: u32, end: u32) -> ChangeCommitmentState {
        let window = ChangeCommitmentWindow {
            range_start: start,
            range_end: end,
            leaf_version: 1,
            max_window: 4096,
        };
        let root = ChangeCommitmentCache::new()
            .root(self.app_keyset(id), window.clone())
            .unwrap();
        ChangeCommitmentState { root, window }
    }
    fn prove(&self, id: &KeysetId, psbt: Psbt, state: ChangeCommitmentState) -> Psbt {
        let proved = ChangeCommitmentCache::new()
            .psbt_with_proofs(psbt, self.app_keyset(id), state)
            .unwrap();
        let roundtrip = Psbt::deserialize(&proved.serialize()).unwrap();
        assert_eq!(proved, roundtrip);
        roundtrip
    }
}

async fn fixture(
    hardware: HardwareType,
    vector: &Vector,
) -> (Bootstrap, FullAccount, TestAuthenticationKeys) {
    let (bootstrap, mut account, keys) = setup_with_overrides(
        hardware,
        true,
        crate::GenServiceOverrides::new().feature_flags(
            [
                (ENFORCEMENT_FLAG.into(), "true".into()),
                ("f8e-mobile-pay-enabled".into(), "true".into()),
                (
                    "electrum-rpc-uri-mainnet".into(),
                    "tcp://127.0.0.1:1".into(),
                ),
                (
                    "electrum-rpc-uri-testnet".into(),
                    "tcp://127.0.0.1:1".into(),
                ),
                ("electrum-rpc-uri-signet".into(), "tcp://127.0.0.1:1".into()),
            ]
            .into(),
        ),
    )
    .await;
    // Install public vector material only; registration itself must go through authenticated HTTP.
    let SpendingKeyset::PrivateMultiSig(keyset) = account
        .spending_keysets
        .get_mut(&account.active_keyset_id)
        .unwrap()
    else {
        unreachable!()
    };
    [keyset.app_pub, keyset.hardware_pub, keyset.server_pub] = vector.bases.map(|x| x.public_key);
    bootstrap
        .services
        .account_repository
        .persist(&Account::Full(account.clone()))
        .await
        .unwrap();
    (bootstrap, account, keys)
}

async fn register(
    bootstrap: &Bootstrap,
    account: &FullAccount,
    keys: &TestAuthenticationKeys,
    state: &ChangeCommitmentState,
) -> ChangeCommitmentState {
    let request = RegisterChangeCommitmentRequest {
        root: state.root.clone(),
        range_start: state.window.range_start,
        range_end: state.window.range_end,
        leaf_version: 1,
    };
    let token = get_test_access_token_for_cognito_user(&CognitoUser::App(account.id.clone()));
    let auth = if account.active_hardware_type().unwrap() == HardwareType::W3 {
        let header = proof_header(
            &request,
            &account.active_keyset_id,
            &token,
            "01",
            keys,
            true,
            true,
            Action::RegisterChangeCommitment,
        );
        w3_builder(account, &token, &header)
    } else {
        builder(account, &account.active_keyset_id).authenticated(
            &account.id,
            Some(keys.app.secret_key),
            Some(keys.hw.secret_key),
        )
    };
    let (status, value) = send(&bootstrap.router, auth, &request).await;
    assert_eq!(status, StatusCode::OK, "{value}");
    // Discard the response as a restored app would, then use the authoritative keyset GET.
    let client = super::super::requests::axum::TestClient::new(bootstrap.router.clone()).await;
    let read = client.get_account_keysets(&account.id.to_string()).await;
    assert_eq!(read.status_code, StatusCode::OK, "{}", read.body_string);
    let read: Value = serde_json::from_str(&read.body_string).unwrap();
    let stored: ChangeCommitment =
        serde_json::from_value(read["keysets"][0]["change_commitment"].clone()).unwrap();
    assert_eq!(stored, current(bootstrap, account).await);
    assert_eq!(stored.root, state.root);
    assert!(read["keysets"][0].get("max_change_index").is_none());
    ChangeCommitmentState {
        root: stored.root,
        window: ChangeCommitmentWindow {
            range_start: stored.range_start,
            range_end: stored.range_end,
            leaf_version: stored.leaf_version,
            max_window: 4096,
        },
    }
}

async fn records(
    bootstrap: &Bootstrap,
    account: &FullAccount,
) -> Vec<HashMap<String, database::aws_sdk_dynamodb::types::AttributeValue>> {
    let connection = bootstrap.services.account_repository.get_connection();
    let rows = connection
        .client
        .query()
        .table_name(
            connection
                .get_table_name(DatabaseObject::DailySpendingRecord)
                .unwrap(),
        )
        .key_condition_expression("account_id = :id")
        .expression_attribute_values(
            ":id",
            database::aws_sdk_dynamodb::types::AttributeValue::S(account.id.to_string()),
        )
        .send()
        .await
        .unwrap();
    rows.items.unwrap_or_default()
}

async fn limit(bootstrap: &Bootstrap, account: &FullAccount, active: bool, amount: u64) {
    bootstrap
        .services
        .account_service
        .fetch_and_update_spend_limit(FetchAndUpdateSpendingLimitInput {
            account_id: &account.id,
            new_spending_limit: Some(SpendingLimit {
                active,
                amount: Money {
                    amount,
                    currency_code: USD,
                },
                ..Default::default()
            }),
        })
        .await
        .unwrap();
}

async fn execute(
    bootstrap: &Bootstrap,
    account: &FullAccount,
    psbt: &Psbt,
    wsm: &MockServer,
    mode: EnforcementMode,
    flags: Option<HashMap<String, String>>,
) -> Result<Psbt, SigningError> {
    let services = &bootstrap.services;
    let flags = match flags {
        Some(flags) => feature_flags::config::Config::new_with_overrides(flags)
            .to_service()
            .await
            .unwrap(),
        None => services.feature_flags_service.clone(),
    };
    let factory = SigningStrategyFactory::new(
        SigningProcessor::new(
            Arc::new(WsmClient::new(&wsm.base_url()).unwrap()),
            flags.clone(),
            services.broadcaster.clone(),
        ),
        services.screener_service.clone(),
        services.exchange_rate_service.clone(),
        services.daily_spend_record_service.clone(),
        services.signed_psbt_cache_service.clone(),
        flags,
    );
    let current = services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account.id,
        })
        .await
        .unwrap();
    let config = Config {
        use_local_currency_exchange: true,
        wik_pub_key: current.hardware_auth_pubkey,
        change_commitment_enforcement: mode,
    };
    factory
        .construct_strategy(
            &current,
            config,
            &current.active_keyset_id,
            psbt.clone(),
            None,
            &default_electrum_rpc_uris(),
            None,
        )
        .await?
        .execute()
        .await
}

fn expect_rule(error: SigningError, expected: SpendRuleCheckError) {
    let SigningError::SpendRuleCheckFailed(errors) = error else {
        panic!("expected {expected:?}, got {error:?}")
    };
    assert!(errors.0.contains(&expected), "{errors:?}");
}

#[tokio::test]
async fn w1_and_w3_registration_metadata_restore_and_app_proofs_reach_wsm() {
    for vector in Vector::all() {
        for hardware in [HardwareType::W1, HardwareType::W3] {
            let (bootstrap, account, keys) = fixture(hardware, &vector).await;
            let start = vector.n("range_start");
            let state = vector.state(
                &account.active_keyset_id,
                start,
                start + vector.n("range_count"),
            );
            assert_eq!(state.root, vector.value["root"].as_str().unwrap());
            let state = register(&bootstrap, &account, &keys, &state).await;
            let indices: Vec<_> = vector.value["outputs"]
                .as_array()
                .unwrap()
                .iter()
                .map(|o| o["index"].as_u64().unwrap() as u32)
                .collect();
            let proved = vector.prove(&account.active_keyset_id, vector.unsigned(&indices), state);
            for (output, expected) in proved
                .outputs
                .iter()
                .zip(vector.value["outputs"].as_array().unwrap())
            {
                assert_eq!(
                    hex::encode(&output.proprietary[&proof_key()]),
                    expected["proof"].as_str().unwrap()
                );
                assert_eq!(
                    hex::encode(output.witness_script.as_ref().unwrap().as_bytes()),
                    expected["witness_script"].as_str().unwrap()
                );
            }
            limit(&bootstrap, &account, true, 5000).await;
            let wsm = MockServer::start_async().await;
            let call = wsm.mock_async(|when, then| {
                when.method(httpmock::Method::POST).path("/v2/sign-psbt").json_body_partial(json!({"root_key_id":account.active_keyset_id.to_string(), "psbt": proved.to_string()}).to_string());
                then.status(500).json_body(json!({"message":"integration WSM sentinel"}));
            }).await;
            let result = execute(
                &bootstrap,
                &account,
                &proved,
                &wsm,
                EnforcementMode::Staged,
                None,
            )
            .await;
            if indices.iter().any(|i| *i > MAX_CHANGE_INDEX) {
                expect_rule(
                    result.unwrap_err(),
                    SpendRuleCheckError::ChangeIndexLimitExceeded {
                        max_change_index: MAX_CHANGE_INDEX,
                    },
                );
                call.assert_hits_async(0).await;
            } else {
                assert!(
                    matches!(result, Err(SigningError::PsbtSigning(_))),
                    "{result:?}"
                );
                call.assert_hits_async(1).await;
            }
            assert!(bootstrap
                .services
                .signed_psbt_cache_service
                .get(proved.unsigned_tx.compute_txid())
                .await
                .unwrap()
                .is_none());
            for record in records(&bootstrap, &account).await {
                assert!(record["spending_entries"].as_l().unwrap().is_empty());
            }
        }
    }
}

#[tokio::test]
async fn app_proof_mutations_reject_before_records_cache_or_wsm() {
    let vector = Vector::all().remove(2);
    let (bootstrap, account, keys) = fixture(HardwareType::W3, &vector).await;
    let state = register(
        &bootstrap,
        &account,
        &keys,
        &vector.state(&account.active_keyset_id, 19, 26),
    )
    .await;
    let original = vector.prove(&account.active_keyset_id, vector.unsigned(&[19, 25]), state);
    let wsm = MockServer::start_async().await;
    let call = wsm
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST);
            then.status(500);
        })
        .await;
    let before = records(&bootstrap, &account).await;
    assert!(before.is_empty());
    for mutation in 0..7 {
        let mut psbt = original.clone();
        match mutation {
            0 => {
                psbt.outputs[1].proprietary.remove(&proof_key());
            }
            1 => {
                psbt.outputs[1].proprietary.insert(proof_key(), vec![1, 0]);
            }
            2 => {
                psbt.outputs[1].proprietary.get_mut(&proof_key()).unwrap()[1..5]
                    .copy_from_slice(&0u32.to_le_bytes());
            }
            3 => {
                let proof = psbt.outputs[0].proprietary[&proof_key()].clone();
                psbt.outputs[1].proprietary.insert(proof_key(), proof);
            }
            role => {
                // Forge one member of the ordered triple and make the script consistent with it.
                // A script/tweak mismatch alone would only classify the output as ordinary outflow.
                let role = (role - 4) as usize;
                let key = tweak_key(vector.bases[role].public_key);
                let other = psbt.outputs[0].proprietary[&key].clone();
                psbt.outputs[1].proprietary.insert(key, other);
                let tweaked = vector
                    .bases
                    .iter()
                    .map(|base| {
                        let tweak = bdk_utils::bdk::bitcoin::secp256k1::Scalar::from_be_bytes(
                            psbt.outputs[1].proprietary[&tweak_key(base.public_key)]
                                .clone()
                                .try_into()
                                .unwrap(),
                        )
                        .unwrap();
                        base.public_key
                            .add_exp_tweak(&Secp256k1::new(), &tweak)
                            .unwrap()
                    })
                    .collect();
                let desc = Descriptor::new_wsh_sortedmulti(2, tweaked).unwrap();
                psbt.unsigned_tx.output[1].script_pubkey = desc.script_pubkey();
                psbt.outputs[1].witness_script = Some(desc.script_code().unwrap());
            }
        }
        // The HTTP handler exercises wire decoding and the production strategy factory.
        let client = super::super::requests::axum::TestClient::new(bootstrap.router.clone()).await;
        let response = client
            .sign_transaction_with_keyset(
                &account.id,
                &account.active_keyset_id,
                &SignTransactionData {
                    psbt: psbt.to_string(),
                    ..Default::default()
                },
            )
            .await;
        assert_eq!(
            response.status_code,
            StatusCode::BAD_REQUEST,
            "{}",
            response.body_string
        );
        let error: Value = serde_json::from_str(&response.body_string).unwrap();
        assert_eq!(error["errors"][0]["code"], "CHANGE_PROOF_INVALID");
        expect_rule(
            execute(
                &bootstrap,
                &account,
                &psbt,
                &wsm,
                EnforcementMode::Staged,
                None,
            )
            .await
            .unwrap_err(),
            SpendRuleCheckError::ChangeProofInvalid {
                range_start: 19,
                range_end: 26,
            },
        );
        assert_eq!(records(&bootstrap, &account).await, before);
        assert!(bootstrap
            .services
            .signed_psbt_cache_service
            .get(psbt.unsigned_tx.compute_txid())
            .await
            .unwrap()
            .is_none());
    }
    call.assert_hits_async(0).await;
}

#[tokio::test]
async fn replacement_rejects_cached_old_proof_and_cannot_raise_global_m() {
    let vector = Vector::all().remove(2);
    let (bootstrap, account, keys) = fixture(HardwareType::W3, &vector).await;
    let id = &account.active_keyset_id;
    let original = register(
        &bootstrap,
        &account,
        &keys,
        &vector.state(id, MAX_CHANGE_INDEX - 1, MAX_CHANGE_INDEX + 1),
    )
    .await;
    let old_proof = vector.prove(id, vector.unsigned(&[MAX_CHANGE_INDEX]), original);
    // Cache presence must never let an old-root proof skip current registration verification.
    bootstrap
        .services
        .signed_psbt_cache_service
        .put(old_proof.clone())
        .await
        .unwrap();
    let txid = old_proof.unsigned_tx.compute_txid();
    let cached_before = serde_json::to_value(
        bootstrap
            .services
            .signed_psbt_cache_service
            .get(txid)
            .await
            .unwrap(),
    )
    .unwrap();
    let before = records(&bootstrap, &account).await;
    let replacement = register(
        &bootstrap,
        &account,
        &keys,
        &vector.state(id, MAX_CHANGE_INDEX, MAX_CHANGE_INDEX + 2),
    )
    .await;
    let wsm = MockServer::start_async().await;
    let call = wsm
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST);
            then.status(500);
        })
        .await;
    expect_rule(
        execute(
            &bootstrap,
            &account,
            &old_proof,
            &wsm,
            EnforcementMode::Staged,
            None,
        )
        .await
        .unwrap_err(),
        SpendRuleCheckError::ChangeProofInvalid {
            range_start: MAX_CHANGE_INDEX,
            range_end: MAX_CHANGE_INDEX + 2,
        },
    );
    let renewed = vector.prove(id, old_proof, replacement.clone());
    // A valid inclusive-M proof reaches the next rule. No Mobile Pay limit was installed.
    assert!(matches!(
        execute(
            &bootstrap,
            &account,
            &renewed,
            &wsm,
            EnforcementMode::Staged,
            None
        )
        .await,
        Err(SigningError::MissingMobilePaySettings)
    ));
    for state in [
        replacement,
        vector.state(id, MAX_CHANGE_INDEX + 1, MAX_CHANGE_INDEX + 3),
    ] {
        // Read/re-register each root, so both a straddling and wholly-above-M window are exercised.
        let current = register(&bootstrap, &account, &keys, &state).await;
        let above = vector.prove(id, vector.unsigned(&[MAX_CHANGE_INDEX + 1]), current);
        expect_rule(
            execute(
                &bootstrap,
                &account,
                &above,
                &wsm,
                EnforcementMode::Staged,
                None,
            )
            .await
            .unwrap_err(),
            SpendRuleCheckError::ChangeIndexLimitExceeded {
                max_change_index: MAX_CHANGE_INDEX,
            },
        );
    }
    assert_eq!(records(&bootstrap, &account).await, before);
    assert_eq!(
        serde_json::to_value(
            bootstrap
                .services
                .signed_psbt_cache_service
                .get(txid)
                .await
                .unwrap()
        )
        .unwrap(),
        cached_before
    );
    call.assert_hits_async(0).await;
}

#[tokio::test]
async fn signing_factory_obeys_staged_cutover_and_explicit_kill_switch() {
    let vector = Vector::all().remove(2);
    let (bootstrap, account, _) = fixture(HardwareType::W1, &vector).await;
    let psbt = vector.unsigned(&[]);
    let wsm = MockServer::start_async().await;
    let call = wsm
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST);
            then.status(500);
        })
        .await;
    for value in [None, Some("malformed"), Some("false"), Some("true")] {
        for mode in [EnforcementMode::Staged, EnforcementMode::Cutover] {
            let flags = value
                .map(|v| [(ENFORCEMENT_FLAG.into(), v.into())].into())
                .unwrap_or_default();
            let error = execute(&bootstrap, &account, &psbt, &wsm, mode, Some(flags))
                .await
                .unwrap_err();
            if value == Some("true") || (mode == EnforcementMode::Cutover && value != Some("false"))
            {
                expect_rule(error, SpendRuleCheckError::ChangeCommitmentRequired);
            } else {
                assert!(
                    matches!(error, SigningError::MissingMobilePaySettings),
                    "{error:?}"
                );
            }
        }
    }
    call.assert_hits_async(0).await;
}

#[tokio::test]
async fn valid_app_proofs_do_not_bypass_inactive_or_outflow_limits() {
    let vector = Vector::all().remove(2);
    let (bootstrap, account, keys) = fixture(HardwareType::W1, &vector).await;
    let state = register(
        &bootstrap,
        &account,
        &keys,
        &vector.state(&account.active_keyset_id, 19, 26),
    )
    .await;
    let proved = vector.prove(&account.active_keyset_id, vector.unsigned(&[19]), state);
    let wsm = MockServer::start_async().await;
    let call = wsm
        .mock_async(|when, then| {
            when.method(httpmock::Method::POST);
            then.status(500);
        })
        .await;
    limit(&bootstrap, &account, false, 5000).await;
    expect_rule(
        execute(
            &bootstrap,
            &account,
            &proved,
            &wsm,
            EnforcementMode::Staged,
            None,
        )
        .await
        .unwrap_err(),
        SpendRuleCheckError::SpendLimitInactive,
    );
    limit(&bootstrap, &account, true, 0).await;
    let error = execute(
        &bootstrap,
        &account,
        &proved,
        &wsm,
        EnforcementMode::Staged,
        None,
    )
    .await
    .unwrap_err();
    let SigningError::SpendRuleCheckFailed(errors) = error else {
        panic!("{error:?}")
    };
    // The 100,000-sat input returns 1,000 sats as change; the debit includes the miner fee.
    assert!(
        errors
            .0
            .iter()
            .any(|e| matches!(e, SpendRuleCheckError::SpendLimitExceeded(99_000, 0, 0))),
        "{errors:?}"
    );
    assert!(bootstrap
        .services
        .signed_psbt_cache_service
        .get(proved.unsigned_tx.compute_txid())
        .await
        .unwrap()
        .is_none());
    let mut mismatched = proved.clone();
    mismatched.unsigned_tx.output[0].script_pubkey =
        mismatched.unsigned_tx.output[1].script_pubkey.clone();
    // A proof cannot exempt a nonmatching script: no verified change means the full input is debited.
    expect_rule(
        execute(
            &bootstrap,
            &account,
            &mismatched,
            &wsm,
            EnforcementMode::Staged,
            None,
        )
        .await
        .unwrap_err(),
        SpendRuleCheckError::SpendLimitExceeded(100_000, 0, 0),
    );
    let other_vector = Vector::all().remove(0);
    let (other_bootstrap, other, other_keys) = fixture(HardwareType::W1, &other_vector).await;
    let other_state = register(
        &other_bootstrap,
        &other,
        &other_keys,
        &other_vector.state(&other.active_keyset_id, 19, 26),
    )
    .await;
    let mut wrong_context = other_vector.prove(
        &other.active_keyset_id,
        other_vector.unsigned(&[19]),
        other_state,
    );
    // Same position/range/proof depth, but proof bytes authenticate another keyset context.
    wrong_context.outputs[0].proprietary.insert(
        proof_key(),
        proved.outputs[0].proprietary[&proof_key()].clone(),
    );
    expect_rule(
        execute(
            &other_bootstrap,
            &other,
            &wrong_context,
            &wsm,
            EnforcementMode::Staged,
            None,
        )
        .await
        .unwrap_err(),
        SpendRuleCheckError::ChangeProofInvalid {
            range_start: 19,
            range_end: 26,
        },
    );
    call.assert_hits_async(0).await;
}
