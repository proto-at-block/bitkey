//! Route-level regression tests: gate resolution cannot depend on client headers,
//! and rejected requests must not alter existing limits, spend records or cache.
use super::{
    gen_services_with_overrides,
    lib::{create_full_account, create_full_account_v2, create_new_authkeys},
    mobile_pay_tests::build_mobile_pay_request,
    requests::axum::TestClient,
};
use crate::GenServiceOverrides;
use account::service::{FetchAccountInput, FetchAndUpdateSpendingLimitInput};
use bdk_utils::bdk::bitcoin::{absolute::LockTime, psbt::Psbt, transaction::Version, Transaction};
use database::ddb::{DatabaseObject, Repository};
use http::StatusCode;
use mobile_pay::{change_commitment::ENFORCEMENT_FLAG, routes::SignTransactionData};
use serde_json::Value;
use time::OffsetDateTime;
use types::account::{
    bitcoin::Network,
    entities::{Account, HardwareType},
    keys::FullAccountAuthKeys,
    spending::{ChangeCommitment, SpendingKeyset},
};
use types::account::{money::Money, spend_limit::SpendingLimit};
use types::currencies::CurrencyCode::USD;

#[tokio::test]
async fn enforced_private_setup_preserves_limits_until_registered_and_legacy_is_unchanged() {
    for private in [false, true] {
        let overrides = GenServiceOverrides::new()
            .feature_flags([(ENFORCEMENT_FLAG.into(), "true".into())].into());
        let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
        let keys = create_new_authkeys(&mut context);
        let auth = FullAccountAuthKeys {
            hardware_type: HardwareType::W1,
            ..keys.clone().into()
        };
        let created = if private {
            create_full_account_v2(
                &mut context,
                &bootstrap.services,
                Network::BitcoinSignet,
                Some(auth),
            )
            .await
        } else {
            create_full_account(
                &mut context,
                &bootstrap.services,
                Network::BitcoinSignet,
                Some(auth),
            )
            .await
        };
        let client = TestClient::new(bootstrap.router.clone()).await;
        let existing = SpendingLimit {
            active: true,
            amount: Money {
                amount: 5000,
                currency_code: USD,
            },
            ..Default::default()
        };
        bootstrap
            .services
            .account_service
            .fetch_and_update_spend_limit(FetchAndUpdateSpendingLimitInput {
                account_id: &created.id,
                new_spending_limit: Some(existing.clone()),
            })
            .await
            .unwrap();
        let changed = SpendingLimit {
            amount: Money {
                amount: 7000,
                currency_code: USD,
            },
            ..existing.clone()
        };
        // TestClient deliberately sends only auth headers, no installation/version headers.
        let response = client
            .put_mobile_pay(
                &created.id,
                &build_mobile_pay_request(changed.clone()),
                &keys,
            )
            .await;
        assert_eq!(
            response.status_code,
            if private {
                StatusCode::BAD_REQUEST
            } else {
                StatusCode::OK
            },
            "{}",
            response.body_string
        );
        let mut account = bootstrap
            .services
            .account_service
            .fetch_full_account(FetchAccountInput {
                account_id: &created.id,
            })
            .await
            .unwrap();
        if private {
            let body: Value = serde_json::from_str(&response.body_string).unwrap();
            assert_eq!(body["errors"][0]["code"], "CHANGE_COMMITMENT_REQUIRED");
            assert!(body["errors"][0].get("detail").is_none());
            assert_eq!(account.spending_limit, Some(existing));
            assert_eq!(
                client.get_mobile_pay(&created.id, &keys).await.status_code,
                StatusCode::OK
            );
            let SpendingKeyset::PrivateMultiSig(keyset) = account
                .spending_keysets
                .get_mut(&account.active_keyset_id)
                .unwrap()
            else {
                unreachable!()
            };
            keyset.change_commitment = Some(ChangeCommitment {
                root: "00".repeat(32),
                range_start: 0,
                range_end: 1,
                leaf_version: 1,
                registered_at: OffsetDateTime::now_utc(),
            });
            bootstrap
                .services
                .account_repository
                .persist(&Account::Full(account))
                .await
                .unwrap();
            assert_eq!(
                client
                    .put_mobile_pay(
                        &created.id,
                        &build_mobile_pay_request(changed.clone()),
                        &keys
                    )
                    .await
                    .status_code,
                StatusCode::OK
            );
        }
        let account = bootstrap
            .services
            .account_service
            .fetch_full_account(FetchAccountInput {
                account_id: &created.id,
            })
            .await
            .unwrap();
        assert_eq!(account.spending_limit, Some(changed));
    }
}

#[tokio::test]
async fn no_change_signing_requires_commitment_before_spend_record_or_cache_side_effects() {
    let overrides = GenServiceOverrides::new().feature_flags(
        [
            (ENFORCEMENT_FLAG.into(), "true".into()),
            ("f8e-mobile-pay-enabled".into(), "true".into()),
            (
                "electrum-rpc-uri-mainnet".into(),
                "ssl://electrum.blockstream.info:50002".into(),
            ),
            (
                "electrum-rpc-uri-testnet".into(),
                "ssl://electrum.blockstream.info:60002".into(),
            ),
            (
                "electrum-rpc-uri-signet".into(),
                "ssl://bitkey-test.mempool.space:60602".into(),
            ),
        ]
        .into(),
    );
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let account = create_full_account_v2(
        &mut context,
        &bootstrap.services,
        Network::BitcoinSignet,
        None,
    )
    .await;
    let account = bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account.id,
        })
        .await
        .unwrap();
    let client = TestClient::new(bootstrap.router.clone()).await;
    let psbt = Psbt::from_unsigned_tx(Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: vec![],
        output: vec![],
    })
    .unwrap();
    let txid = psbt.unsigned_tx.compute_txid();
    let before_cache = bootstrap
        .services
        .signed_psbt_cache_service
        .get(txid)
        .await
        .unwrap();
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
    let body: Value = serde_json::from_str(&response.body_string).unwrap();
    assert_eq!(body["errors"][0]["code"], "CHANGE_COMMITMENT_REQUIRED");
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
        serde_json::to_value(before_cache).unwrap()
    );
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
    assert!(
        rows.items().is_empty(),
        "rejection must not even create empty daily records"
    );
    let persisted = bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account.id,
        })
        .await
        .unwrap();
    assert_eq!(persisted.spending_limit, account.spending_limit);
}

#[tokio::test]
async fn invalid_and_above_ceiling_proofs_reject_before_any_record_or_cache_write() {
    use bdk_utils::bdk::{
        bitcoin::{
            psbt::{raw::ProprietaryKey, Output},
            secp256k1::{Scalar, Secp256k1},
            Amount, TxOut,
        },
        miniscript::Descriptor,
    };
    use crypto::chaincode_delegation::{
        change_commitment::{keyset_context, leaf_hash},
        common::{
            PROPRIETARY_KEY_PREFIX, PROPRIETARY_KEY_SUBTYPE, PROPRIETARY_KEY_SUBTYPE_CHANGE_PROOF,
        },
    };
    let overrides = GenServiceOverrides::new().feature_flags(
        [
            (ENFORCEMENT_FLAG.into(), "true".into()),
            ("f8e-mobile-pay-enabled".into(), "true".into()),
            (
                "electrum-rpc-uri-mainnet".into(),
                "ssl://electrum.blockstream.info:50002".into(),
            ),
            (
                "electrum-rpc-uri-testnet".into(),
                "ssl://electrum.blockstream.info:60002".into(),
            ),
            (
                "electrum-rpc-uri-signet".into(),
                "ssl://bitkey-test.mempool.space:60602".into(),
            ),
        ]
        .into(),
    );
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let created = create_full_account_v2(
        &mut context,
        &bootstrap.services,
        Network::BitcoinSignet,
        None,
    )
    .await;
    let client = TestClient::new(bootstrap.router.clone()).await;
    for invalid in [true, false] {
        let mut account = bootstrap
            .services
            .account_service
            .fetch_full_account(FetchAccountInput {
                account_id: &created.id,
            })
            .await
            .unwrap();
        let SpendingKeyset::PrivateMultiSig(keyset) = account
            .spending_keysets
            .get_mut(&account.active_keyset_id)
            .unwrap()
        else {
            unreachable!()
        };
        let keys = [keyset.app_pub, keyset.hardware_pub, keyset.server_pub];
        let tweaks = [Scalar::from_be_bytes([7; 32]).unwrap(); 3];
        let root = leaf_hash(&keyset_context(&keys), &tweaks);
        keyset.change_commitment = Some(ChangeCommitment {
            root: if invalid {
                "ff".repeat(32)
            } else {
                hex::encode(root)
            },
            range_start: 10001,
            range_end: 10002,
            leaf_version: 1,
            registered_at: OffsetDateTime::now_utc(),
        });
        let desc = Descriptor::new_wsh_sortedmulti(
            2,
            keys.iter()
                .zip(tweaks)
                .map(|(k, t)| k.add_exp_tweak(&Secp256k1::new(), &t).unwrap())
                .collect(),
        )
        .unwrap();
        let mut psbt = Psbt::from_unsigned_tx(Transaction {
            version: Version::TWO,
            lock_time: LockTime::ZERO,
            input: vec![],
            output: vec![TxOut {
                value: Amount::from_sat(2345),
                script_pubkey: desc.script_pubkey(),
            }],
        })
        .unwrap();
        let mut output = Output {
            witness_script: Some(desc.script_code().unwrap()),
            ..Default::default()
        };
        for (key, tweak) in keys.iter().zip(tweaks) {
            output.proprietary.insert(
                ProprietaryKey {
                    prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
                    subtype: PROPRIETARY_KEY_SUBTYPE,
                    key: key.serialize().to_vec(),
                },
                tweak.to_be_bytes().to_vec(),
            );
        }
        output.proprietary.insert(
            ProprietaryKey {
                prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
                subtype: PROPRIETARY_KEY_SUBTYPE_CHANGE_PROOF,
                key: vec![],
            },
            vec![1, 0, 0, 0, 0],
        );
        psbt.outputs[0] = output;
        bootstrap
            .services
            .account_repository
            .persist(&Account::Full(account.clone()))
            .await
            .unwrap();
        let txid = psbt.unsigned_tx.compute_txid();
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
        let body: Value = serde_json::from_str(&response.body_string).unwrap();
        assert_eq!(
            body["errors"][0]["code"],
            if invalid {
                "CHANGE_PROOF_INVALID"
            } else {
                "CHANGE_INDEX_LIMIT_EXCEEDED"
            }
        );
        let detail: Value =
            serde_json::from_str(body["errors"][0]["detail"].as_str().unwrap()).unwrap();
        assert_eq!(
            detail,
            if invalid {
                serde_json::json!({"rangeStart":10001,"rangeEnd":10002})
            } else {
                serde_json::json!({"maxChangeIndex":10000})
            }
        );
        assert!(bootstrap
            .services
            .signed_psbt_cache_service
            .get(txid)
            .await
            .unwrap()
            .is_none());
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
        assert!(rows.items().is_empty());
    }
}
