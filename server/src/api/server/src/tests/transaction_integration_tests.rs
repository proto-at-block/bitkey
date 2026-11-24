use std::{
    collections::{HashMap, HashSet},
    str::FromStr,
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
};

use crypto::chaincode_delegation::{
    HwAccountLevelDescriptorPublicKeys, Keyset, UntweakedPsbt, XpubWithOrigin,
};
use http::StatusCode;

use mockall::mock;
use serde_json::json;
use ulid::Ulid;

use account::service::{tests::default_electrum_rpc_uris, FetchAccountInput};
use bdk_utils::{
    bdk::{
        bitcoin::{
            bip32::{DerivationPath, Xpriv as ExtendedPrivKey, Xpub as ExtendedPubKey},
            ecdsa,
            key::Secp256k1,
            psbt::Psbt,
            secp256k1::Message,
            Address, Amount, FeeRate, Network as BdkNetwork, OutPoint, PublicKey, Txid,
        },
        keys::DescriptorPublicKey,
        miniscript::descriptor::{DescriptorXKey, Wildcard},
        AddressInfo, KeychainKind, SignOptions, Wallet,
    },
    electrum::electrum_client::Error as ElectrumClientError,
    error::BdkUtilError,
    DescriptorKeyset, ElectrumRpcUris, TransactionBroadcasterTrait,
};
use external_identifier::ExternalIdentifier;
use mobile_pay::routes::{
    ensure_destination_still_active, sign_sweep_for_account, Config as MobilePayConfig,
    SignTransactionData, SignTransactionError,
};
use onboarding::routes::RotateSpendingKeysetRequest;
use rstest::rstest;
use types::{
    account::{
        bitcoin::Network,
        entities::{
            Account, DescriptorBackup, DescriptorBackupsSet, FullAccount,
            TransactionVerificationPolicy,
        },
        identifiers::AccountId,
        money::Money,
        spend_limit::SpendingLimit,
        spending::SpendingKeyset,
    },
    currencies::CurrencyCode::{self, USD},
    transaction_verification::{
        entities::{
            BitcoinDisplayUnit, PolicyUpdate, PolicyUpdateMoney, TransactionVerification,
            TransactionVerificationPending,
        },
        router::PutTransactionVerificationPolicyRequest,
        TransactionVerificationId,
    },
};

use crate::tests::lib::wallet_protocol::WalletFixture;
use crate::tests::lib::wallet_protocol::{
    build_app_signed_psbt_for_protocol, build_sweep_psbt_for_protocol,
    build_sweep_psbt_for_protocol_with_fee_overstating_inputs, check_finalized_psbt, setup_fixture,
    sweep_destination_for_ccd, SweepDestination, WalletTestProtocol,
};
use crate::tests::lib::{
    create_default_account_with_private_wallet, create_inactive_spending_keyset_for_account,
    gen_external_wallet_address, predefined_descriptor_public_keys, predefined_server_root_xpub,
};
use crate::tests::mobile_pay_tests::build_mobile_pay_request;
use crate::tests::requests::axum::TestClient;
use crate::tests::requests::Response;
use crate::tests::{gen_services, gen_services_with_overrides, GenServiceOverrides};
use crate::Bootstrap;
use account::service::tests::TestAuthenticationKeys;
use types::account::identifiers::KeysetId;

use account::service::tests::create_descriptor_keys;
use axum::response::IntoResponse;
use errors::ApiError;
use experimentation::claims::ExperimentationClaims;
use mobile_pay::error::SigningError;
use mobile_pay::routes::{
    prepare_sweep, PrepareSweepInput, SignTransactionResponse, SweepPreparation,
};
use mobile_pay::signing_processor::SigningProcessor;
use mobile_pay::signing_strategies::{PreparedSweep, SigningStrategy, SigningStrategyFactory};
use mobile_pay::spend_rules::errors::SpendRuleCheckError;
use onboarding::routes::CreateKeysetRequest;
use types::account::entities::{v2::SpendingKeysetInputV2, SpendingKeysetInput};

use bdk_utils::generate_electrum_rpc_uris;

mock! {
    TransactionBroadcaster { }
    impl TransactionBroadcasterTrait for TransactionBroadcaster {
        fn broadcast(
            &self,
            network: bdk_utils::bdk::bitcoin::Network,
            transaction: &mut Psbt,
            rpc_uris: &ElectrumRpcUris
        ) -> Result<(), BdkUtilError>;
    }
}

async fn sign_transaction_test(
    override_account_id: bool,
    with_inputs: Vec<OutPoint>,
    override_psbt: Option<&'static str>,
    expected_status: StatusCode,
    expect_broadcast: bool, // Should the test expect a transaction to be broadcast?
    broadcast_failure_mode: Option<BroadcastFailureMode>, // Should the test double return an ApiError?
    wallet_protocol: WalletTestProtocol,
) {
    let expected_error_code = broadcast_failure_mode
        .as_ref()
        .map(BroadcastFailureMode::expected_error_code);
    let mut broadcaster_mock = MockTransactionBroadcaster::new();
    broadcaster_mock
        .expect_broadcast()
        .times(if expect_broadcast { 1 } else { 0 })
        .returning(move |_, _, _| match broadcast_failure_mode {
            Some(BroadcastFailureMode::Generic) => Err(BdkUtilError::TransactionBroadcastError(
                ElectrumClientError::Message("Fail".to_string()),
            )),
            // Specific protocol failure to test true positive case
            Some(BroadcastFailureMode::ElectrumInputAlreadySpent) => {
                Err(BdkUtilError::TransactionInputAlreadySpentError)
            }
            // Another mempool transaction spends the same input
            Some(BroadcastFailureMode::ElectrumTransactionConflict) => {
                Err(BdkUtilError::TransactionConflictError)
            }
            // Generic protocol failure to guard against type-1 (false-positive) errors
            Some(BroadcastFailureMode::ElectrumGeneric) => {
                Err(BdkUtilError::TransactionBroadcastError(
                    ElectrumClientError::Protocol(json!({"code": -77,"message": "Fail"})),
                ))
            }
            None => Ok(()),
        });

    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_mock));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;
    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();
    let transfer_amount = 1_000;

    let (app_signed_psbt, expected_wallet_debit) = if let Some(override_psbt) = override_psbt {
        (override_psbt.to_string(), None)
    } else {
        let psbt = build_app_signed_psbt_for_protocol(
            &mut fixture,
            gen_external_wallet_address(),
            transfer_amount,
            &with_inputs,
        );
        let expected_wallet_debit = transfer_amount + psbt.fee().unwrap().to_sat();
        (psbt.to_string(), Some(expected_wallet_debit))
    };

    let limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 5_000,
            currency_code: USD,
        },
        ..Default::default()
    };

    let account_id = if override_account_id {
        AccountId::new(Ulid(400)).unwrap()
    } else {
        // In this case, we can setup mobile pay so our code can check some spend conditions
        let request = build_mobile_pay_request(limit);
        let mobile_pay_response = client
            .put_mobile_pay(&fixture.account.id, &request, &keys)
            .await;
        assert_eq!(
            mobile_pay_response.status_code,
            StatusCode::OK,
            "{}",
            mobile_pay_response.body_string
        );
        fixture.account.id
    };

    // Only check mobile pay spent amounts when we have a valid account
    let current_spent = if !override_account_id {
        Some(
            client
                .get_mobile_pay(&account_id, &keys)
                .await
                .body
                .unwrap()
                .mobile_pay()
                .unwrap()
                .spent,
        )
    } else {
        None
    };

    let actual_response = client
        .sign_transaction_with_keyset(
            &account_id,
            &fixture.account.active_keyset_id,
            &SignTransactionData {
                psbt: app_signed_psbt,
                ..Default::default()
            },
        )
        .await;

    let final_spent = if !override_account_id {
        Some(
            client
                .get_mobile_pay(&account_id, &keys)
                .await
                .body
                .unwrap()
                .mobile_pay()
                .unwrap()
                .spent,
        )
    } else {
        None
    };

    assert_eq!(
        actual_response.status_code, expected_status,
        "{}",
        actual_response.body_string
    );

    if let Some(expected_error_code) = expected_error_code {
        let body: serde_json::Value = serde_json::from_str(&actual_response.body_string).unwrap();
        assert_eq!(
            body["errors"][0]["code"], expected_error_code,
            "{}",
            actual_response.body_string
        );
    }

    // Only assert on spent amounts if we have valid mobile pay data
    if let (Some(current), Some(final_amount)) = (current_spent, final_spent) {
        if expect_broadcast {
            // Once broadcast is attempted, the spent amount remains recorded even if broadcast fails.
            assert_eq!(
                final_amount.amount,
                current.amount + expected_wallet_debit.unwrap()
            );
        } else {
            // If broadcast is not attempted, spent amount should remain unchanged.
            assert_eq!(final_amount.amount, current.amount);
        }
    }
}

#[rstest]
#[case::test_sign_transaction_success(
    false,
    vec![OutPoint {
        txid: Txid::from_str("4ee151877683e05a6c0cecc54e9e5a3af3a3741850285e73a908898b66312d7b").unwrap(),
        vout: 0,
    },
    OutPoint {
        txid: Txid::from_str("8a65b99a749c974cefc465a1156bce0b7cf7d990fa256fc605124c913d19aeb3").unwrap(),
        vout: 1,
    }],
    None,
    StatusCode::OK,
    true,
    None
)]
#[case::test_sign_transaction_with_no_existing_account(
    true,
    vec![],
    Some("cHNidP8BAIkBAAAAARba0uJxgoOu4Qb4Hl2O4iC/zZhhEJZ7+5HuZDe8gkB5AQAAAAD/////AugDAAAAAAAAIgAgF5/lDEQhJZCBD9n6jaI46jvtUEg38/2j1s1PTw0lkcbugQEAAAAAACIAIBef5QxEISWQgQ/Z+o2iOOo77VBIN/P9o9bNT08NJZHGAAAAAAABAOoCAAAAAAEB97UeXCkIkrURS0D1VEse6bslADCfk6muDzWMawqsSkoAAAAAAP7///8CTW7uAwAAAAAWABT3EVvw7PVw4dEmLqWe/v9ETcBTtKCGAQAAAAAAIgAgF5/lDEQhJZCBD9n6jaI46jvtUEg38/2j1s1PTw0lkcYCRzBEAiBswJbFVv3ixdepzHonCMI1BujKEjxMHQ2qKmhVjVkiMAIgdcn1gzW+S4utbYQlfMHdVlpmK4T6onLbN+QCda1UVsYBIQJQtXaqHMYW0tBOmIEwjeBpTORXNrsO4FMWhqCf8feXXClTIgABASughgEAAAAAACIAIBef5QxEISWQgQ/Z+o2iOOo77VBIN/P9o9bNT08NJZHGAQVpUiECF0P0bwdqX4NvwdYkr9Vxkao2/0yB1rcqgHW1tXkVvlYhA4j/DyKUDUrb8kg9K4UAclJV/1Vgs/De/yOcz9L6e1AYIQPSBYIG9nN3JQbL65BnavWnmjgjoYn/Z6rmvHogngpbI1OuIgYCF0P0bwdqX4NvwdYkr9Vxkao2/0yB1rcqgHW1tXkVvlYEIgnl9CIGA4j/DyKUDUrb8kg9K4UAclJV/1Vgs/De/yOcz9L6e1AYBJhPJu0iBgPSBYIG9nN3JQbL65BnavWnmjgjoYn/Z6rmvHogngpbIwR2AHgNACICAhdD9G8Hal+Db8HWJK/VcZGqNv9Mgda3KoB1tbV5Fb5WBCIJ5fQiAgOI/w8ilA1K2/JIPSuFAHJSVf9VYLPw3v8jnM/S+ntQGASYTybtIgID0gWCBvZzdyUGy+uQZ2r1p5o4I6GJ/2eq5rx6IJ4KWyMEdgB4DQAiAgIXQ/RvB2pfg2/B1iSv1XGRqjb/TIHWtyqAdbW1eRW+VgQiCeX0IgIDiP8PIpQNStvySD0rhQByUlX/VWCz8N7/I5zP0vp7UBgEmE8m7SICA9IFggb2c3clBsvrkGdq9aeaOCOhif9nqua8eiCeClsjBHYAeA0A"),
    StatusCode::NOT_FOUND,
    false,
    None
)]
#[case::test_sign_transaction_with_invalid_psbt(
    false,
    vec![],
    Some("cHNidP8BAIkBAAAAARba0uJxgoOu4Qb4Hl2O4iC/zZhhEJZ7+5HuZDe8gkB5AQAAAAD/////AugDAAAAAAAAIgAgF5/lDEQhJZCBD9n6jaI46jvtUEg38/2j1s1PTw0lkcbugQEAAAAAACIAIBef5QxEISWQgQ/Z+o2iOOo77VBIN/P9o9bNT08NJZHGAAAAAAABAOoCAAAAAAEB97UeXCkIkrURS0D1VEse6bslADCfk6muDzWMawqsSkoAAAAAAP7///8CTW7uAwAAAAAWABT3EVvw7PVw4dEmLqWe/v9ETcBTtKCGAQAAAAAAIgAgF5/lDEQhJZCBD9n6jaI46jvtUEg38/2j1s1PTw0lkcYCRzBEAiBswJbFVv3ixdepzHonCMI1BujKEjxMHQ2qKmhVjVkiMAIgdcn1gzW+S4utbYQlfMHdVlpmK4T6onLbN+QCda1UVsYBIQJQtXaqHMYW0tBOmIEwjeBpTORXNrsO4FMWhqCf8feXXClTIgABASughgEAAAAAACIAIBef5QxEISWQgQ/Z+o2iOOo77VBIN/P9o9bNT08NJZHGAQVpUiECF0P0bwdqX4NvwdYkr9Vxkao2/0yB1rcqgHW1tXkVvlYhA4j/DyKUDUrb8kg9K4UAclJV/1Vgs/De/yOcz9L6e1AYIQPSBYIG9nN3JQbL65BnavWnmjgjoYn/Z6rmvHogngpbI1OuIgYCF0P0bwdqX4NvwdYkr9Vxkao2/0yB1rcqgHW1tXkVvlYEIgnl9CIGA4j/DyKUDUrb8kg9K4UAclJV/1Vgs/De/yOcz9L6e1AYBJhPJu0iBgPSBYIG9nN3JQbL65BnavWnmjgjoYn/Z6rmvHogngpbIwR2AHgNACICAhdD9G8Hal+Db8HWJK/VcZGqNv9Mgda3KoB1tbV5Fb5WBCIJ5fQiAgOI/w8ilA1K2/JIPSuFAHJSVf9VYLPw3v8jnM/S+ntQGASYTybtIgID0gWCBvZzdyUGy+uQZ2r1p5o4I6GJ/2eq5rx6IJ4KWyMEdgB4DQAiAgIXQ/RvB2pfg2/B1iSv1XGRqjb/TIHWtyqAdbW1eRW+VgQiCeX0IgIDiP8PIpQNStvySD0rhQByUlX/VWCz8N7/I5zP0vp7UBgEmE8m7SICA9IFggb2c3clBsvrkGdq9aeaOCOhif9nqua8eiCeClsjBHYAeA0A"),
    StatusCode::BAD_REQUEST,
    false,
    None
)]
#[case::test_sign_transaction_fail_broadcast(
    false,
    vec![
        OutPoint {
            txid: Txid::from_str("bf3e40a813154cfca0bf52e7323491c4b6a4c6a67bf48abb2feed82a886fcb07").unwrap(),
            vout: 0,
        }
    ],
    None,
    StatusCode::INTERNAL_SERVER_ERROR,
    true,
    Some(BroadcastFailureMode::Generic)
)]
#[case::test_sign_transaction_fail_broadcast_electrum(
    false,
    vec![OutPoint {
        txid: Txid::from_str("e8ea0e7bf354897e850a664a687d508983708ad3dee40cd0c95001c6e490c97c").unwrap(),
        vout: 0,
    }],
    None,
    StatusCode::INTERNAL_SERVER_ERROR,
    true,
    Some(BroadcastFailureMode::ElectrumGeneric)
)]
#[case::test_sign_transaction_fail_broadcast_input_already_spent(
    false,
    vec![OutPoint {
        txid: Txid::from_str("2f00e1e8466c18ee5044c1868bc985a566b46559384f6bde00ffbd7e46fe456c").unwrap(),
        vout: 0,
    }],
    None,
    StatusCode::CONFLICT,
    true,
    Some(BroadcastFailureMode::ElectrumInputAlreadySpent)
)]
#[case::test_sign_transaction_fail_broadcast_transaction_conflict(
    false,
    vec![OutPoint {
        txid: Txid::from_str("2f00e1e8466c18ee5044c1868bc985a566b46559384f6bde00ffbd7e46fe456c").unwrap(),
        vout: 0,
    }],
    None,
    StatusCode::CONFLICT,
    true,
    Some(BroadcastFailureMode::ElectrumTransactionConflict)
)]
#[tokio::test]
async fn test_sign_transaction(
    #[case] override_account_id: bool,
    #[case] with_inputs: Vec<OutPoint>,
    #[case] override_psbt: Option<&'static str>,
    #[case] expected_status: StatusCode,
    #[case] expect_broadcast: bool,
    #[case] broadcast_failure_mode: Option<BroadcastFailureMode>,
) {
    sign_transaction_test(
        override_account_id,
        with_inputs,
        override_psbt,
        expected_status,
        expect_broadcast,
        broadcast_failure_mode,
        WalletTestProtocol::Legacy,
    )
    .await
}

#[rstest]
#[case::test_sign_transaction_success(
    false,
    vec![OutPoint {
        txid: Txid::from_str("61bad0730512d6e729284b63bc55879ed5e7bcf3a9224c4f3038fdb03bd91036").unwrap(),
        vout: 1,
    },
    OutPoint {
        txid: Txid::from_str("61bad0730512d6e729284b63bc55879ed5e7bcf3a9224c4f3038fdb03bd91036").unwrap(),
        vout: 2,
    }],
    None,
    StatusCode::OK,
    true,
    None
)]
#[case::test_sign_transaction_with_no_existing_account(
    true,
    vec![],
    Some("cHNidP8BAIkBAAAAARba0uJxgoOu4Qb4Hl2O4iC/zZhhEJZ7+5HuZDe8gkB5AQAAAAD/////AugDAAAAAAAAIgAgF5/lDEQhJZCBD9n6jaI46jvtUEg38/2j1s1PTw0lkcbugQEAAAAAACIAIBef5QxEISWQgQ/Z+o2iOOo77VBIN/P9o9bNT08NJZHGAAAAAAABAOoCAAAAAAEB97UeXCkIkrURS0D1VEse6bslADCfk6muDzWMawqsSkoAAAAAAP7///8CTW7uAwAAAAAWABT3EVvw7PVw4dEmLqWe/v9ETcBTtKCGAQAAAAAAIgAgF5/lDEQhJZCBD9n6jaI46jvtUEg38/2j1s1PTw0lkcYCRzBEAiBswJbFVv3ixdepzHonCMI1BujKEjxMHQ2qKmhVjVkiMAIgdcn1gzW+S4utbYQlfMHdVlpmK4T6onLbN+QCda1UVsYBIQJQtXaqHMYW0tBOmIEwjeBpTORXNrsO4FMWhqCf8feXXClTIgABASughgEAAAAAACIAIBef5QxEISWQgQ/Z+o2iOOo77VBIN/P9o9bNT08NJZHGAQVpUiECF0P0bwdqX4NvwdYkr9Vxkao2/0yB1rcqgHW1tXkVvlYhA4j/DyKUDUrb8kg9K4UAclJV/1Vgs/De/yOcz9L6e1AYIQPSBYIG9nN3JQbL65BnavWnmjgjoYn/Z6rmvHogngpbI1OuIgYCF0P0bwdqX4NvwdYkr9Vxkao2/0yB1rcqgHW1tXkVvlYEIgnl9CIGA4j/DyKUDUrb8kg9K4UAclJV/1Vgs/De/yOcz9L6e1AYBJhPJu0iBgPSBYIG9nN3JQbL65BnavWnmjgjoYn/Z6rmvHogngpbIwR2AHgNACICAhdD9G8Hal+Db8HWJK/VcZGqNv9Mgda3KoB1tbV5Fb5WBCIJ5fQiAgOI/w8ilA1K2/JIPSuFAHJSVf9VYLPw3v8jnM/S+ntQGASYTybtIgID0gWCBvZzdyUGy+uQZ2r1p5o4I6GJ/2eq5rx6IJ4KWyMEdgB4DQAiAgIXQ/RvB2pfg2/B1iSv1XGRqjb/TIHWtyqAdbW1eRW+VgQiCeX0IgIDiP8PIpQNStvySD0rhQByUlX/VWCz8N7/I5zP0vp7UBgEmE8m7SICA9IFggb2c3clBsvrkGdq9aeaOCOhif9nqua8eiCeClsjBHYAeA0A"),
    StatusCode::NOT_FOUND,
    false,
    None
)]
#[case::test_sign_transaction_with_invalid_psbt(
    false,
    vec![],
    Some("cHNidP8BAIkBAAAAARba0uJxgoOu4Qb4Hl2O4iC/zZhhEJZ7+5HuZDe8gkB5AQAAAAD/////AugDAAAAAAAAIgAgF5/lDEQhJZCBD9n6jaI46jvtUEg38/2j1s1PTw0lkcbugQEAAAAAACIAIBef5QxEISWQgQ/Z+o2iOOo77VBIN/P9o9bNT08NJZHGAAAAAAABAOoCAAAAAAEB97UeXCkIkrURS0D1VEse6bslADCfk6muDzWMawqsSkoAAAAAAP7///8CTW7uAwAAAAAWABT3EVvw7PVw4dEmLqWe/v9ETcBTtKCGAQAAAAAAIgAgF5/lDEQhJZCBD9n6jaI46jvtUEg38/2j1s1PTw0lkcYCRzBEAiBswJbFVv3ixdepzHonCMI1BujKEjxMHQ2qKmhVjVkiMAIgdcn1gzW+S4utbYQlfMHdVlpmK4T6onLbN+QCda1UVsYBIQJQtXaqHMYW0tBOmIEwjeBpTORXNrsO4FMWhqCf8feXXClTIgABASughgEAAAAAACIAIBef5QxEISWQgQ/Z+o2iOOo77VBIN/P9o9bNT08NJZHGAQVpUiECF0P0bwdqX4NvwdYkr9Vxkao2/0yB1rcqgHW1tXkVvlYhA4j/DyKUDUrb8kg9K4UAclJV/1Vgs/De/yOcz9L6e1AYIQPSBYIG9nN3JQbL65BnavWnmjgjoYn/Z6rmvHogngpbI1OuIgYCF0P0bwdqX4NvwdYkr9Vxkao2/0yB1rcqgHW1tXkVvlYEIgnl9CIGA4j/DyKUDUrb8kg9K4UAclJV/1Vgs/De/yOcz9L6e1AYBJhPJu0iBgPSBYIG9nN3JQbL65BnavWnmjgjoYn/Z6rmvHogngpbIwR2AHgNACICAhdD9G8Hal+Db8HWJK/VcZGqNv9Mgda3KoB1tbV5Fb5WBCIJ5fQiAgOI/w8ilA1K2/JIPSuFAHJSVf9VYLPw3v8jnM/S+ntQGASYTybtIgID0gWCBvZzdyUGy+uQZ2r1p5o4I6GJ/2eq5rx6IJ4KWyMEdgB4DQAiAgIXQ/RvB2pfg2/B1iSv1XGRqjb/TIHWtyqAdbW1eRW+VgQiCeX0IgIDiP8PIpQNStvySD0rhQByUlX/VWCz8N7/I5zP0vp7UBgEmE8m7SICA9IFggb2c3clBsvrkGdq9aeaOCOhif9nqua8eiCeClsjBHYAeA0A"),
    StatusCode::BAD_REQUEST,
    false,
    None
)]
#[case::test_sign_transaction_fail_broadcast(
    false,
    vec![
        OutPoint {
            txid: Txid::from_str("61bad0730512d6e729284b63bc55879ed5e7bcf3a9224c4f3038fdb03bd91036").unwrap(),
            vout: 3,
        }
    ],
    None,
    StatusCode::INTERNAL_SERVER_ERROR,
    true,
    Some(BroadcastFailureMode::Generic)
)]
#[case::test_sign_transaction_fail_broadcast_electrum(
    false,
    vec![OutPoint {
        txid: Txid::from_str("61bad0730512d6e729284b63bc55879ed5e7bcf3a9224c4f3038fdb03bd91036").unwrap(),
        vout: 4,
    }],
    None,
    StatusCode::INTERNAL_SERVER_ERROR,
    true,
    Some(BroadcastFailureMode::ElectrumGeneric)
)]
#[case::test_sign_transaction_fail_broadcast_input_already_spent(
    false,
    vec![OutPoint {
        txid: Txid::from_str("61bad0730512d6e729284b63bc55879ed5e7bcf3a9224c4f3038fdb03bd91036").unwrap(),
        vout: 5,
    }],
    None,
    StatusCode::CONFLICT,
    true,
    Some(BroadcastFailureMode::ElectrumInputAlreadySpent)
)]
#[case::test_sign_transaction_fail_broadcast_transaction_conflict(
    false,
    vec![OutPoint {
        txid: Txid::from_str("61bad0730512d6e729284b63bc55879ed5e7bcf3a9224c4f3038fdb03bd91036").unwrap(),
        vout: 5,
    }],
    None,
    StatusCode::CONFLICT,
    true,
    Some(BroadcastFailureMode::ElectrumTransactionConflict)
)]
#[tokio::test]
async fn test_sign_transaction_private_ccd(
    #[case] override_account_id: bool,
    #[case] with_inputs: Vec<OutPoint>,
    #[case] override_psbt: Option<&'static str>,
    #[case] expected_status: StatusCode,
    #[case] expect_broadcast: bool,
    #[case] broadcast_failure_mode: Option<BroadcastFailureMode>,
) {
    sign_transaction_test(
        override_account_id,
        with_inputs,
        override_psbt,
        expected_status,
        expect_broadcast,
        broadcast_failure_mode,
        WalletTestProtocol::PrivateCcd,
    )
    .await
}

#[rstest]
#[case::new_transaction(false)]
#[case::orphaned_cache_entry(true)]
#[tokio::test]
async fn test_failed_broadcast_remains_counted_against_spending_limit(
    #[case] prepopulate_cache: bool,
) {
    let attempts = AtomicUsize::new(0);
    let mut broadcaster_mock = MockTransactionBroadcaster::new();
    broadcaster_mock
        .expect_broadcast()
        .times(2)
        .returning(move |_, _, _| {
            let attempt = attempts.fetch_add(1, Ordering::SeqCst);
            if attempt == 0 {
                Err(BdkUtilError::TransactionBroadcastError(
                    ElectrumClientError::Message("Fail".to_string()),
                ))
            } else {
                Ok(())
            }
        });

    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_mock));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture = setup_fixture(
        &mut context,
        &client,
        &bootstrap.services,
        WalletTestProtocol::Legacy,
    )
    .await;
    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();
    let transfer_amount = 1_000;

    // Configure mobile pay so spending records are present.
    let limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 5_000,
            currency_code: USD,
        },
        ..Default::default()
    };
    let request = build_mobile_pay_request(limit);
    let mobile_pay_response = client
        .put_mobile_pay(&fixture.account.id, &request, &keys)
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    let psbt = build_app_signed_psbt_for_protocol(
        &mut fixture,
        gen_external_wallet_address(),
        transfer_amount,
        &[],
    );
    let expected_wallet_debit = transfer_amount + psbt.fee().unwrap().to_sat();
    let txid = psbt.unsigned_tx.compute_txid();
    if prepopulate_cache {
        bootstrap
            .services
            .signed_psbt_cache_service
            .put(psbt.clone())
            .await
            .unwrap();
    }
    let psbt = psbt.to_string();

    let request_data = SignTransactionData {
        psbt: psbt.clone(),
        ..Default::default()
    };

    let current_spent = client
        .get_mobile_pay(&fixture.account.id, &keys)
        .await
        .body
        .unwrap()
        .mobile_pay()
        .unwrap()
        .spent
        .amount;

    // The broadcast result is ambiguous, so the failed request remains charged.
    let first_response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &request_data,
        )
        .await;
    assert_eq!(
        first_response.status_code,
        StatusCode::INTERNAL_SERVER_ERROR
    );

    let spent_after_failure = client
        .get_mobile_pay(&fixture.account.id, &keys)
        .await
        .body
        .unwrap()
        .mobile_pay()
        .unwrap()
        .spent
        .amount;
    assert_eq!(spent_after_failure, current_spent + expected_wallet_debit);
    assert!(bootstrap
        .services
        .signed_psbt_cache_service
        .get(txid)
        .await
        .unwrap()
        .is_some());

    // A retry can broadcast the transaction without charging it a second time.
    let second_response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &request_data,
        )
        .await;
    assert_eq!(second_response.status_code, StatusCode::OK);

    let spent_after_success = client
        .get_mobile_pay(&fixture.account.id, &keys)
        .await
        .body
        .unwrap()
        .mobile_pay()
        .unwrap()
        .spent
        .amount;
    assert_eq!(spent_after_success, current_spent + expected_wallet_debit);
}

#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private_ccd(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn test_orphaned_cache_entry_does_not_skip_spending_record(
    #[case] wallet_protocol: WalletTestProtocol,
) {
    let mut broadcaster_mock = MockTransactionBroadcaster::new();
    broadcaster_mock
        .expect_broadcast()
        .once()
        .returning(|_, _, _| Ok(()));

    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_mock));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;
    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;
    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();
    let transfer_amount = 1_000;

    let mobile_pay_response = client
        .put_mobile_pay(
            &fixture.account.id,
            &build_mobile_pay_request(SpendingLimit {
                active: true,
                amount: Money {
                    amount: 5_000,
                    currency_code: USD,
                },
                ..Default::default()
            }),
            &keys,
        )
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    let app_signed_psbt = build_app_signed_psbt_for_protocol(
        &mut fixture,
        gen_external_wallet_address(),
        transfer_amount,
        &[],
    );
    let expected_wallet_debit = transfer_amount + app_signed_psbt.fee().unwrap().to_sat();
    bootstrap
        .services
        .signed_psbt_cache_service
        .put(app_signed_psbt.clone())
        .await
        .unwrap();

    let current_spent = client
        .get_mobile_pay(&fixture.account.id, &keys)
        .await
        .body
        .unwrap()
        .mobile_pay()
        .unwrap()
        .spent
        .amount;
    let response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &SignTransactionData {
                psbt: app_signed_psbt.to_string(),
                ..Default::default()
            },
        )
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    let final_spent = client
        .get_mobile_pay(&fixture.account.id, &keys)
        .await
        .body
        .unwrap()
        .mobile_pay()
        .unwrap()
        .spent
        .amount;
    assert_eq!(final_spent, current_spent + expected_wallet_debit);
}

async fn sign_transaction_with_transaction_verification_test(
    policy: PolicyUpdate,
    include_verification_id: bool,
    expect_success: bool,
    wallet_protocol: WalletTestProtocol,
) {
    let mut broadcaster_mock = MockTransactionBroadcaster::new();
    broadcaster_mock
        .expect_broadcast()
        .times(if expect_success { 1 } else { 0 })
        .returning(move |_, _, _| Ok(()));

    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_mock));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;

    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();

    let app_signed_psbt =
        build_app_signed_psbt_for_protocol(&mut fixture, gen_external_wallet_address(), 2_000, &[]);

    let limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 5_000,
            currency_code: USD,
        },
        ..Default::default()
    };

    // In this case, we can setup mobile pay so our code can check some spend conditions
    let request = build_mobile_pay_request(limit);
    let mobile_pay_response = client
        .put_mobile_pay(&fixture.account.id, &request, &keys)
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    let update_policy_request = client
        .update_transaction_verification_policy(
            &fixture.account.id,
            true,
            false,
            &keys,
            &PutTransactionVerificationPolicyRequest {
                policy,
                use_bip_177: false,
            },
        )
        .await;
    assert_eq!(
        update_policy_request.status_code,
        StatusCode::OK,
        "{}",
        update_policy_request.body_string
    );

    let grant = if include_verification_id {
        let verification_id =
            TransactionVerificationId::gen().expect("Failed to generate verification id");
        let pending_verification = TransactionVerificationPending::new(
            verification_id.clone(),
            fixture.account.id.clone(),
            app_signed_psbt.clone(),
            CurrencyCode::USD,
            BitcoinDisplayUnit::Bitcoin,
            false,
        );
        let confirmation_token = pending_verification.confirmation_token.clone();
        bootstrap
            .services
            .transaction_verification_repository
            .persist(&TransactionVerification::Pending(pending_verification))
            .await
            .expect("Failed to persist verification");
        let TransactionVerification::Success(success) = bootstrap
            .services
            .transaction_verification_service
            .verify_with_confirmation_token(&verification_id, &confirmation_token)
            .await
            .expect("Failed to verify with confirmation token")
        else {
            panic!("Expected success");
        };
        Some(success.signed_hw_grant)
    } else {
        None
    };

    let response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &SignTransactionData {
                psbt: app_signed_psbt.to_string(),
                grant,
            },
        )
        .await;
    assert_eq!(
        response.status_code,
        if expect_success {
            StatusCode::OK
        } else {
            StatusCode::BAD_REQUEST
        },
        "{}",
        response.body_string
    );

    if expect_success {
        check_finalized_psbt(response.body, &fixture.wallet);
    }
}

/// A policy stored before the kill switch was flipped off must not block
/// co-signing: the routes that would let the customer satisfy it are closed, so
/// enforcing it would strand the account behind an approval path it cannot
/// complete. `Always` with no grant is refused when the feature is on (see the
/// `always_without_verification` case below).
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private_ccd(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn sign_transaction_ignores_verification_policy_when_disabled(
    #[case] wallet_protocol: WalletTestProtocol,
) {
    let mut broadcaster_mock = MockTransactionBroadcaster::new();
    broadcaster_mock
        .expect_broadcast()
        .times(1)
        .returning(move |_, _, _| Ok(()));

    // Overrides replace the `test.toml` defaults wholesale, so every flag the
    // signing path resolves has to be repeated alongside the kill switch —
    // unset ones panic on resolution against the offline test LD client.
    let flags = HashMap::from([
        (
            "f8e-transaction-verification-enabled".to_string(),
            "false".to_string(),
        ),
        ("f8e-mobile-pay-enabled".to_string(), "true".to_string()),
        (
            "electrum-rpc-uri-mainnet".to_string(),
            "ssl://electrum.blockstream.info:50002".to_string(),
        ),
        (
            "electrum-rpc-uri-testnet".to_string(),
            "ssl://electrum.blockstream.info:60002".to_string(),
        ),
        (
            "electrum-rpc-uri-signet".to_string(),
            "ssl://bitkey-test.mempool.space:60602".to_string(),
        ),
    ]);
    let overrides = GenServiceOverrides::new()
        .broadcaster(Arc::new(broadcaster_mock))
        .feature_flags(flags);
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;

    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();

    let app_signed_psbt =
        build_app_signed_psbt_for_protocol(&mut fixture, gen_external_wallet_address(), 2_000, &[]);

    let limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 5_000,
            currency_code: USD,
        },
        ..Default::default()
    };
    let mobile_pay_response = client
        .put_mobile_pay(&fixture.account.id, &build_mobile_pay_request(limit), &keys)
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    // The policy route is closed while the switch is off, so write the policy
    // straight to the repository — which is also how a real account would come
    // to hold one, having set it before the switch was flipped. Re-fetch first
    // so persisting doesn't clobber the spending limit just written.
    let account = bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &fixture.account.id,
        })
        .await
        .expect("fetch account");
    bootstrap
        .services
        .account_repository
        .persist(&Account::Full(FullAccount {
            transaction_verification_policy: Some(TransactionVerificationPolicy::Always),
            ..account
        }))
        .await
        .expect("persist policy");

    let response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &SignTransactionData {
                psbt: app_signed_psbt.to_string(),
                grant: None,
            },
        )
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );
    check_finalized_psbt(response.body, &fixture.wallet);
}

#[rstest::rstest]
#[case::never(PolicyUpdate::Never, false, true)]
#[case::always_without_verification(PolicyUpdate::Always, false, false)]
#[case::always_with_verification(PolicyUpdate::Always, true, true)]
#[case::threshold_over_balance(PolicyUpdate::Threshold(PolicyUpdateMoney{
    amount_sats: 10_000,
    amount_fiat: 1_179,
    currency_code: USD,
}), false, true)]
#[case::threshold_under_balance_without_verification(PolicyUpdate::Threshold(PolicyUpdateMoney{
    amount_sats: 5,
    amount_fiat: 0,
    currency_code: USD,
}), false, false)]
#[case::threshold_under_balance_with_verification(PolicyUpdate::Threshold(PolicyUpdateMoney{
    amount_sats: 5,
    amount_fiat: 0,
    currency_code: USD,
}), true, true)]
#[tokio::test]
async fn test_sign_transaction_with_transaction_verification(
    #[case] policy: PolicyUpdate,
    #[case] include_verification_id: bool,
    #[case] expect_success: bool,
) {
    sign_transaction_with_transaction_verification_test(
        policy,
        include_verification_id,
        expect_success,
        WalletTestProtocol::Legacy,
    )
    .await
}

#[rstest::rstest]
#[case::never(PolicyUpdate::Never, false, true)]
#[case::always_without_verification(PolicyUpdate::Always, false, false)]
#[case::always_with_verification(PolicyUpdate::Always, true, true)]
#[case::threshold_over_balance(PolicyUpdate::Threshold(PolicyUpdateMoney{
    amount_sats: 10_000,
    amount_fiat: 1_179,
    currency_code: USD,
}), false, true)]
#[case::threshold_under_balance_without_verification(PolicyUpdate::Threshold(PolicyUpdateMoney{
    amount_sats: 5,
    amount_fiat: 0,
    currency_code: USD,
}), false, false)]
#[case::threshold_under_balance_with_verification(PolicyUpdate::Threshold(PolicyUpdateMoney{
    amount_sats: 5,
    amount_fiat: 0,
    currency_code: USD,
}), true, true)]
#[tokio::test]
async fn test_sign_transaction_with_transaction_verification_private_ccd(
    #[case] policy: PolicyUpdate,
    #[case] include_verification_id: bool,
    #[case] expect_success: bool,
) {
    sign_transaction_with_transaction_verification_test(
        policy,
        include_verification_id,
        expect_success,
        WalletTestProtocol::PrivateCcd,
    )
    .await
}

#[derive(Debug)]
enum BroadcastFailureMode {
    Generic,
    ElectrumInputAlreadySpent,
    ElectrumTransactionConflict,
    ElectrumGeneric,
}

impl BroadcastFailureMode {
    /// The exact `errors[0].code` the endpoint must return. The 409 codes must differ from the
    /// generic `CONFLICT` and from each other, so the app can tell them apart.
    fn expected_error_code(&self) -> &'static str {
        match self {
            BroadcastFailureMode::Generic | BroadcastFailureMode::ElectrumGeneric => {
                "INTERNAL_SERVER_ERROR"
            }
            BroadcastFailureMode::ElectrumInputAlreadySpent => "TRANSACTION_INPUT_ALREADY_SPENT",
            BroadcastFailureMode::ElectrumTransactionConflict => "TRANSACTION_CONFLICT",
        }
    }
}

async fn spend_limit_transaction_test(
    max_spend_per_day: u64,
    should_self_addressed_tx: bool,
    invalidate_server_signature: bool,
    expected_status: StatusCode,
    wallet_protocol: WalletTestProtocol,
) {
    let mut broadcaster_mock = MockTransactionBroadcaster::new();
    broadcaster_mock
        .expect_broadcast()
        .times(if expected_status == StatusCode::OK {
            2
        } else {
            0
        })
        .returning(|_, _, _| Ok(()));

    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_mock));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;

    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .expect("Keys not found");
    let recipient = match should_self_addressed_tx {
        true => fixture.wallet.next_unused_address(KeychainKind::External),
        false => gen_external_wallet_address(),
    };
    let app_signed_psbt = build_app_signed_psbt_for_protocol(&mut fixture, recipient, 2_000, &[]);

    let limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: max_spend_per_day,
            currency_code: USD,
        },
        ..Default::default()
    };

    // Set up Mobile Pay to populate PrivilegedAction
    let mobile_pay_request = build_mobile_pay_request(limit.clone());
    let mobile_pay_response = client
        .put_mobile_pay(&fixture.account.id, &mobile_pay_request, &keys)
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    let _srv_sig = if invalidate_server_signature {
        "abeda3".to_string()
    } else {
        "".to_string()
    };

    let request_data = SignTransactionData {
        psbt: app_signed_psbt.to_string(),
        ..Default::default()
    };

    let response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &request_data,
        )
        .await;
    assert_eq!(
        expected_status, response.status_code,
        "{}",
        response.body_string
    );
    check_finalized_psbt(response.body, &fixture.wallet);

    let response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &request_data,
        )
        .await;
    assert_eq!(
        expected_status, response.status_code,
        "{}",
        response.body_string
    );
    check_finalized_psbt(response.body, &fixture.wallet);
}

#[rstest]
#[case::self_addressed_no_movable_funds(0, true, false, StatusCode::BAD_REQUEST)]
#[case::below_spend_limit(2033, false, false, StatusCode::OK)]
#[case::above_limit_to_self(0, true, false, StatusCode::BAD_REQUEST)]
#[case::above_limit_to_external(0, false, false, StatusCode::BAD_REQUEST)]
#[tokio::test]
async fn test_spend_limit_transaction(
    #[case] max_spend_per_day: u64,
    #[case] should_self_addressed_tx: bool,
    #[case] invalidate_server_signature: bool,
    #[case] expected_status: StatusCode,
) {
    spend_limit_transaction_test(
        max_spend_per_day,
        should_self_addressed_tx,
        invalidate_server_signature,
        expected_status,
        WalletTestProtocol::Legacy,
    )
    .await
}

#[rstest]
#[case::self_addressed_no_movable_funds(0, true, false, StatusCode::BAD_REQUEST)]
#[case::below_spend_limit(2033, false, false, StatusCode::OK)]
#[case::above_limit_to_self(0, true, false, StatusCode::BAD_REQUEST)]
#[case::above_limit_to_external(0, false, false, StatusCode::BAD_REQUEST)]
#[tokio::test]
async fn test_spend_limit_transaction_private_ccd(
    #[case] max_spend_per_day: u64,
    #[case] should_self_addressed_tx: bool,
    #[case] invalidate_server_signature: bool,
    #[case] expected_status: StatusCode,
) {
    spend_limit_transaction_test(
        max_spend_per_day,
        should_self_addressed_tx,
        invalidate_server_signature,
        expected_status,
        WalletTestProtocol::PrivateCcd,
    )
    .await
}

#[rstest]
#[case::none_spending_limit(None, false, StatusCode::OK)]
#[case::inactive_spending_limit(
    Some(SpendingLimit { active: false, amount: Money { amount: 42, currency_code: USD }, ..Default::default() }),
    false,
    StatusCode::OK
)]
#[case::limit_below_balance(
    Some(SpendingLimit { active: true, amount: Money { amount: 0, currency_code: USD }, ..Default::default() }),
    false,
    StatusCode::OK
)]
#[case::to_external_address(None, true, StatusCode::BAD_REQUEST)]
#[tokio::test]
async fn test_bypass_mobile_spend_limit_for_sweep_legacy(
    #[case] spending_limit: Option<SpendingLimit>,
    #[case] target_external_address: bool,
    #[case] expected_status: StatusCode,
) {
    bypass_mobile_spend_limit_for_sweep_test(
        spending_limit,
        target_external_address,
        expected_status,
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await
}

#[rstest]
#[case::none_spending_limit(None, false, StatusCode::OK)]
#[case::inactive_spending_limit(
    Some(SpendingLimit { active: false, amount: Money { amount: 42, currency_code: USD }, ..Default::default() }),
    false,
    StatusCode::OK
)]
#[case::limit_below_balance(
    Some(SpendingLimit { active: true, amount: Money { amount: 0, currency_code: USD }, ..Default::default() }),
    false,
    StatusCode::OK
)]
#[case::to_external_address(None, true, StatusCode::BAD_REQUEST)]
#[tokio::test]
async fn test_bypass_mobile_spend_limit_for_sweep_private(
    #[case] spending_limit: Option<SpendingLimit>,
    #[case] target_external_address: bool,
    #[case] expected_status: StatusCode,
) {
    bypass_mobile_spend_limit_for_sweep_test(
        spending_limit,
        target_external_address,
        expected_status,
        WalletTestProtocol::PrivateCcd,
        WalletTestProtocol::PrivateCcd,
    )
    .await
}

#[rstest]
#[case::none_spending_limit(None, false, StatusCode::OK)]
#[case::inactive_spending_limit(
    Some(SpendingLimit { active: false, amount: Money { amount: 42, currency_code: USD }, ..Default::default() }),
    false,
    StatusCode::OK
)]
#[case::limit_below_balance(
    Some(SpendingLimit { active: true, amount: Money { amount: 0, currency_code: USD }, ..Default::default() }),
    false,
    StatusCode::OK
)]
#[case::to_external_address(None, true, StatusCode::BAD_REQUEST)]
#[tokio::test]
async fn test_bypass_mobile_spend_limit_for_sweep_migration(
    #[case] spending_limit: Option<SpendingLimit>,
    #[case] target_external_address: bool,
    #[case] expected_status: StatusCode,
) {
    bypass_mobile_spend_limit_for_sweep_test(
        spending_limit,
        target_external_address,
        expected_status,
        WalletTestProtocol::Legacy,
        WalletTestProtocol::PrivateCcd,
    )
    .await
}

async fn bypass_mobile_spend_limit_for_sweep_test(
    spending_limit: Option<SpendingLimit>,
    target_external_address: bool,
    expected_status: StatusCode,
    source_protocol: WalletTestProtocol,
    dest_protocol: WalletTestProtocol,
) {
    // The server returns the signed sweep and never broadcasts it (the app
    // does), whether or not the request is accepted.
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, source_protocol).await;

    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .expect("Keys not found");
    let inactive_keyset_id = fixture.account.active_keyset_id.clone();
    let (active_keyset_id, (app_xpub, hw_xpub)) = create_inactive_spending_keyset_for_account(
        &context,
        &client,
        &fixture.account.id,
        Network::BitcoinSignet,
        dest_protocol,
    )
    .await;

    let dest_backup = match dest_protocol {
        WalletTestProtocol::Legacy => DescriptorBackup::Legacy {
            keyset_id: active_keyset_id.clone(),
            sealed_descriptor: Default::default(),
        },
        WalletTestProtocol::PrivateCcd => DescriptorBackup::Private {
            keyset_id: active_keyset_id.clone(),
            sealed_descriptor: Default::default(),
            sealed_server_root_xpub: Default::default(),
        },
    };

    let response = client
        .update_descriptor_backups(
            &fixture.account.id.to_string(),
            &DescriptorBackupsSet {
                wrapped_ssek: vec![],
                descriptor_backups: vec![dest_backup],
            },
            Some(&keys),
        )
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    let response = client
        .rotate_to_spending_keyset(
            &fixture.account.id.to_string(),
            &active_keyset_id.to_string(),
            &RotateSpendingKeysetRequest {},
            &keys,
        )
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    let account = bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &fixture.account.id,
        })
        .await
        .unwrap();

    let app_signed_psbt = if target_external_address {
        build_sweep_psbt_for_protocol(
            &mut fixture,
            SweepDestination::External(gen_external_wallet_address().address),
        )
    } else {
        match dest_protocol {
            WalletTestProtocol::Legacy => {
                let active_descriptor_keyset: DescriptorKeyset = account
                    .spending_keysets
                    .get(&active_keyset_id)
                    .unwrap()
                    .optional_legacy_multi_sig()
                    .unwrap()
                    .to_owned()
                    .into();

                let electrum_rpc_uris = default_electrum_rpc_uris();
                let active_wallet = active_descriptor_keyset
                    .generate_wallet(true, &electrum_rpc_uris)
                    .unwrap();

                build_sweep_psbt_for_protocol(
                    &mut fixture,
                    SweepDestination::External(
                        active_wallet
                            .peek_address(KeychainKind::External, 0)
                            .address,
                    ),
                )
            }
            WalletTestProtocol::PrivateCcd => {
                // Here, we use the new XPUBs that were generated when
                // `create_inactive_spending_keyset_for_account` was called, and the server xpub
                // that we know would always be the same
                let active_keyset = account.spending_keysets.get(&active_keyset_id).unwrap();
                let server_pub = match active_keyset {
                    SpendingKeyset::PrivateMultiSig(k) => k.server_pub,
                    _ => panic!("Expected PrivateMultiSig keyset for PrivateCcd protocol"),
                };
                // The server never has a chain code, so we simulate an app generating one for us
                let server_root_xpub =
                    predefined_server_root_xpub(active_keyset.network(), server_pub);
                let server_dpub = {
                    let unhardened_path = DerivationPath::from_str("m/84/1/0").unwrap();
                    let derived_xpub = server_root_xpub
                        .derive_pub(&Secp256k1::new(), &unhardened_path)
                        .expect("derived server xpub");
                    let origin = (server_root_xpub.fingerprint(), unhardened_path);
                    DescriptorPublicKey::XPub(DescriptorXKey {
                        origin: Some(origin),
                        xkey: derived_xpub,
                        derivation_path: DerivationPath::default(),
                        wildcard: Wildcard::Unhardened,
                    })
                };

                // We create a BDK wallet without syncing, to generate a sweep address
                // This MUST be the first index.
                let descriptor_keyset = DescriptorKeyset::new(
                    active_keyset.network().into(),
                    app_xpub.clone(),
                    hw_xpub.clone(),
                    server_dpub.clone(),
                );

                let wallet = Wallet::create_single(
                    descriptor_keyset
                        .receiving()
                        .into_multisig_descriptor()
                        .unwrap(),
                )
                .network(active_keyset.network().into())
                .create_wallet_no_persist()
                .unwrap();

                let sweep_address = wallet.peek_address(KeychainKind::External, 0).address;
                let destination =
                    sweep_destination_for_ccd(app_xpub, hw_xpub, server_root_xpub, sweep_address);
                build_sweep_psbt_for_protocol(&mut fixture, destination)
            }
        }
    };

    if let Some(limit) = spending_limit.clone() {
        // Set up Mobile Pay
        let mobile_pay_request = build_mobile_pay_request(limit.clone());
        let mobile_pay_response = client
            .put_mobile_pay(&account.id, &mobile_pay_request, &keys)
            .await;
        assert_eq!(
            mobile_pay_response.status_code,
            StatusCode::OK,
            "{}",
            mobile_pay_response.body_string
        );
    }

    let request_data = SignTransactionData {
        psbt: app_signed_psbt.to_string(),
        ..Default::default()
    };

    // Send the sweep transaction
    let response = client
        .sign_transaction_with_keyset(&account.id, &inactive_keyset_id, &request_data)
        .await;
    assert_eq!(
        expected_status, response.status_code,
        "{}",
        response.body_string
    );
    check_finalized_psbt(response.body, &fixture.wallet);
}

async fn disabled_mobile_pay_spend_limit_test(wallet_protocol: WalletTestProtocol) {
    let (mut context, bootstrap) = gen_services().await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;
    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .expect("Keys not found");
    let recipient = gen_external_wallet_address();
    let app_signed_psbt = build_app_signed_psbt_for_protocol(&mut fixture, recipient, 2_000, &[]);

    let limit = SpendingLimit {
        active: false,
        amount: Money {
            amount: 42,
            currency_code: USD,
        },
        ..Default::default()
    };

    // Set Mobile Pay to disabled
    let mobile_pay_request = build_mobile_pay_request(limit.clone());
    let mobile_pay_response = client
        .put_mobile_pay(&fixture.account.id, &mobile_pay_request, &keys)
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    // Attempt Mobile Pay
    let actual_response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &SignTransactionData {
                psbt: app_signed_psbt.to_string(),
                ..Default::default()
            },
        )
        .await;
    assert_eq!(actual_response.status_code, StatusCode::FORBIDDEN,);
}

#[tokio::test]
async fn test_disabled_mobile_pay_spend_limit() {
    disabled_mobile_pay_spend_limit_test(WalletTestProtocol::Legacy).await
}

#[tokio::test]
async fn test_disabled_mobile_pay_spend_limit_private_ccd() {
    disabled_mobile_pay_spend_limit_test(WalletTestProtocol::PrivateCcd).await
}

async fn mismatched_account_id_keyproof_test(wallet_protocol: WalletTestProtocol) {
    let broadcaster_mock = MockTransactionBroadcaster::new();

    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_mock));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;
    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();

    // Attempt to set up Mobile Pay with a different account id
    let limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 5_000,
            currency_code: USD,
        },
        ..Default::default()
    };

    // Should fail keyproof check
    let request = build_mobile_pay_request(limit);
    let mobile_pay_response = client
        .put_mobile_pay_with_keyproof_account_id(
            &fixture.account.id,
            &AccountId::new(Ulid(400)).unwrap(),
            &request,
            &keys,
        )
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::UNAUTHORIZED,
        "{}",
        mobile_pay_response.body_string
    );

    // Set up Mobile Pay with correct account id
    let mobile_pay_response = client
        .put_mobile_pay(&fixture.account.id, &request, &keys)
        .await;
    // Ensure Mobile Pay was set up correctly
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    // Attempt to sign a transaction with a different account id
    let app_signed_psbt =
        build_app_signed_psbt_for_protocol(&mut fixture, gen_external_wallet_address(), 2_000, &[])
            .to_string();
    let response = client
        .sign_transaction_with_keyset_and_keyproof_account_id(
            &fixture.account.id,
            &AccountId::new(Ulid(400)).unwrap(),
            &fixture.account.active_keyset_id,
            &SignTransactionData {
                psbt: app_signed_psbt,
                ..Default::default()
            },
        )
        .await;

    // Should fail keyproof check
    assert_eq!(
        response.status_code,
        StatusCode::UNAUTHORIZED,
        "{}",
        response.body_string
    );
}

#[tokio::test]
async fn test_mismatched_account_id_keyproof() {
    mismatched_account_id_keyproof_test(WalletTestProtocol::Legacy).await
}

#[tokio::test]
async fn test_mismatched_account_id_keyproof_private_ccd() {
    mismatched_account_id_keyproof_test(WalletTestProtocol::PrivateCcd).await
}

async fn fail_sends_to_sanctioned_address_test(wallet_protocol: WalletTestProtocol) {
    let blocked_address_info = AddressInfo {
        index: 0,
        address: Address::from_str("tb1q763lyaz775cnd86mf7v59t4589fpejfrxwg0c2")
            .unwrap()
            .assume_checked(),
        keychain: KeychainKind::External,
    };
    let blocked_hash_set = HashSet::from([blocked_address_info.clone().to_string()]);
    let overrides = GenServiceOverrides::new().blocked_addresses(blocked_hash_set);

    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;
    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();

    let limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 5_000,
            currency_code: USD,
        },
        ..Default::default()
    };

    // Setup Mobile Pay
    let request = build_mobile_pay_request(limit);
    let mobile_pay_response = client
        .put_mobile_pay(&fixture.account.id, &request, &keys)
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    let app_signed_psbt =
        build_app_signed_psbt_for_protocol(&mut fixture, blocked_address_info, 2_000, &[])
            .to_string();

    let request_data = SignTransactionData {
        psbt: app_signed_psbt.to_string(),
        ..Default::default()
    };

    let response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &request_data,
        )
        .await;

    assert_eq!(
        response.status_code,
        StatusCode::UNAVAILABLE_FOR_LEGAL_REASONS,
        "{}",
        response.body_string
    );

    let screener_rows = bootstrap
        .services
        .screener_repository
        .test_fetch_for_account_id(&fixture.account.id)
        .await
        .unwrap();
    assert_eq!(1, screener_rows.len())
}

#[tokio::test(flavor = "multi_thread")]
async fn test_fail_sends_to_sanctioned_address() {
    fail_sends_to_sanctioned_address_test(WalletTestProtocol::Legacy).await
}

#[tokio::test(flavor = "multi_thread")]
async fn test_fail_sends_to_sanctioned_address_private_ccd() {
    fail_sends_to_sanctioned_address_test(WalletTestProtocol::PrivateCcd).await
}

async fn fail_to_send_if_kill_switch_is_on_test(wallet_protocol: WalletTestProtocol) {
    let feature_flag_override =
        HashMap::from([("f8e-mobile-pay-enabled".to_string(), "false".to_string())]);
    let overrides = GenServiceOverrides::new().feature_flags(feature_flag_override);

    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;
    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;
    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();
    assert_eq!(fixture.account.spending_limit, None);

    let spend_limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 109_798,
            currency_code: USD,
        },
        ..Default::default()
    };
    let request = build_mobile_pay_request(spend_limit.clone());
    let response = client
        .put_mobile_pay(&fixture.account.id, &request, &keys)
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    let app_signed_psbt =
        build_app_signed_psbt_for_protocol(&mut fixture, gen_external_wallet_address(), 2_000, &[])
            .to_string();
    let actual_response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &fixture.account.active_keyset_id,
            &SignTransactionData {
                psbt: app_signed_psbt,
                ..Default::default()
            },
        )
        .await;
    assert_eq!(actual_response.status_code, StatusCode::FORBIDDEN,);
}

#[tokio::test]
async fn test_fail_to_send_if_kill_switch_is_on() {
    fail_to_send_if_kill_switch_is_on_test(WalletTestProtocol::Legacy).await
}

#[tokio::test]
async fn test_fail_to_send_if_kill_switch_is_on_private_ccd() {
    fail_to_send_if_kill_switch_is_on_test(WalletTestProtocol::PrivateCcd).await
}

async fn fail_if_signed_with_different_wallet_test(wallet_protocol: WalletTestProtocol) {
    let (mut context, bootstrap) = gen_services().await;

    let client = TestClient::new(bootstrap.router).await;
    let mut fixture =
        setup_fixture(&mut context, &client, &bootstrap.services, wallet_protocol).await;
    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .unwrap();

    // Set some spending limit for this account
    let spend_limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 109_798,
            currency_code: USD,
        },
        ..Default::default()
    };
    let request = build_mobile_pay_request(spend_limit.clone());
    let response = client
        .put_mobile_pay(&fixture.account.id, &request, &keys)
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    let secp = Secp256k1::new();
    let master_xprv = ExtendedPrivKey::new_master(BdkNetwork::Bitcoin, &[0; 32]).unwrap();
    let xpub = ExtendedPubKey::from_priv(&secp, &master_xprv);

    // Test PSBT without signatures
    {
        let mut psbt_without_signatures = build_app_signed_psbt_for_protocol(
            &mut fixture,
            gen_external_wallet_address(),
            2_000,
            &[],
        );
        for input in &mut psbt_without_signatures.inputs {
            input.partial_sigs.clear();
        }

        let response = client
            .sign_transaction_with_keyset(
                &fixture.account.id,
                &fixture.account.active_keyset_id,
                &SignTransactionData {
                    psbt: psbt_without_signatures.to_string(),
                    ..Default::default()
                },
            )
            .await;
        assert_eq!(response.status_code, StatusCode::INTERNAL_SERVER_ERROR,);
        assert!(response
            .body_string
            .contains("Input does not only have one signature"));
    }

    // Test PSBT with >1 signatures
    {
        let mut psbt_with_two_signatures = build_app_signed_psbt_for_protocol(
            &mut fixture,
            gen_external_wallet_address(),
            1_000,
            &[],
        );
        for input in &mut psbt_with_two_signatures.inputs {
            let sig = ecdsa::Signature::sighash_all(secp.sign_ecdsa(
                &Message::from_slice(&[0; 32]).unwrap(),
                &master_xprv.private_key,
            ));

            input
                .partial_sigs
                .insert(PublicKey::new(xpub.to_pub().0), sig);
        }

        let response = client
            .sign_transaction_with_keyset(
                &fixture.account.id,
                &fixture.account.active_keyset_id,
                &SignTransactionData {
                    psbt: psbt_with_two_signatures.to_string(),
                    ..Default::default()
                },
            )
            .await;
        assert_eq!(response.status_code, StatusCode::INTERNAL_SERVER_ERROR,);
        assert!(response
            .body_string
            .contains("Input does not only have one signature"));
    }

    // Test PSBT with signature that does not belong to wallet
    {
        let mut psbt_with_attacker_signature = build_app_signed_psbt_for_protocol(
            &mut fixture,
            gen_external_wallet_address(),
            1_000,
            &[],
        );
        for input in &mut psbt_with_attacker_signature.inputs {
            // Clear out all partial signatures, and insert a signature that does not belong to the wallet
            input.partial_sigs.clear();

            let sig = ecdsa::Signature::sighash_all(secp.sign_ecdsa(
                &Message::from_slice(&[0; 32]).unwrap(),
                &master_xprv.private_key,
            ));

            input
                .partial_sigs
                .insert(PublicKey::new(xpub.to_pub().0), sig);
        }

        let response = client
            .sign_transaction_with_keyset(
                &fixture.account.id,
                &fixture.account.active_keyset_id,
                &SignTransactionData {
                    psbt: psbt_with_attacker_signature.to_string(),
                    ..Default::default()
                },
            )
            .await;
        assert_eq!(response.status_code, StatusCode::INTERNAL_SERVER_ERROR,);
        match wallet_protocol {
            WalletTestProtocol::Legacy => {
                assert!(response.body_string.contains("Invalid PSBT"));
            }
            WalletTestProtocol::PrivateCcd => {
                assert!(response.body_string.contains("Failed to finalize PSBT."));
            }
        }
    }
}

#[tokio::test]
async fn test_fail_if_signed_with_different_wallet() {
    fail_if_signed_with_different_wallet_test(WalletTestProtocol::Legacy).await
}

#[tokio::test]
async fn test_fail_if_signed_with_different_wallet_private_ccd() {
    fail_if_signed_with_different_wallet_test(WalletTestProtocol::PrivateCcd).await
}

#[tokio::test]
async fn test_sign_psbt_v2_happy_path() {
    let mut broadcaster_mock = MockTransactionBroadcaster::new();
    broadcaster_mock
        .expect_broadcast()
        .times(1)
        .returning(|_, _, _| Ok(()));

    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_mock));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router).await;

    let (account, mut wallet) =
        create_default_account_with_private_wallet(&mut context, &client, &bootstrap.services)
            .await;

    let limit = SpendingLimit {
        active: true,
        amount: Money {
            amount: 5_000,
            currency_code: USD,
        },
        ..Default::default()
    };

    // In this case, we can setup mobile pay so our code can check some spend conditions
    let request = build_mobile_pay_request(limit);
    let mobile_pay_response = client
        .put_mobile_pay(
            &account.id,
            &request,
            &context
                .get_authentication_keys_for_account_id(&account.id)
                .unwrap(),
        )
        .await;
    assert_eq!(
        mobile_pay_response.status_code,
        StatusCode::OK,
        "{}",
        mobile_pay_response.body_string
    );

    // Simulate app signing a PSBT
    let app_signed_psbt = {
        let psbt = {
            let mut builder = wallet.build_tx();
            builder
                .add_recipient(
                    gen_external_wallet_address().script_pubkey(),
                    Amount::from_sat(30_000),
                )
                .fee_rate(FeeRate::from_sat_per_vb(1).expect("Invalid feerate"));
            builder.finish().expect("Failed to build transaction")
        };

        let predefined_keys = predefined_descriptor_public_keys();
        let hw_descriptor_public_keys = match predefined_keys.hardware_account_dpub {
            DescriptorPublicKey::XPub(DescriptorXKey {
                origin: Some(ref origin),
                xkey,
                ..
            }) => HwAccountLevelDescriptorPublicKeys::new(origin.0, xkey),
            _ => panic!("Unsupported"),
        };

        let keyset = match account
            .spending_keysets
            .get(&account.active_keyset_id)
            .unwrap()
        {
            SpendingKeyset::PrivateMultiSig(k) => k,
            SpendingKeyset::LegacyMultiSig(_) => panic!("Legacy multi sig not supported"),
        };

        let app_account_xpub = match predefined_keys.app_account_descriptor_keypair().1 {
            DescriptorPublicKey::XPub(DescriptorXKey { xkey, .. }) => xkey,
            _ => panic!("Expected XPub descriptor"),
        };

        let mut psbt = UntweakedPsbt::new(psbt)
            .with_source_wallet_tweaks(&Keyset {
                hw_descriptor_public_keys: HwAccountLevelDescriptorPublicKeys::new(
                    hw_descriptor_public_keys.root_fingerprint(),
                    hw_descriptor_public_keys.account_xpub(),
                ),
                server_root_xpub: predefined_server_root_xpub(keyset.network, keyset.server_pub),
                app_account_xpub_with_origin: XpubWithOrigin {
                    fingerprint: predefined_keys.app_root_xprv.fingerprint(&Secp256k1::new()),
                    xpub: app_account_xpub,
                },
            })
            .unwrap()
            .into_psbt();
        wallet.sign(&mut psbt, SignOptions::default()).unwrap();

        psbt
    };

    let response = client
        .sign_transaction_with_keyset(
            &account.id,
            &account.active_keyset_id,
            &SignTransactionData {
                psbt: app_signed_psbt.to_string(),
                ..Default::default()
            },
        )
        .await;

    assert_eq!(response.status_code, StatusCode::OK);
    check_finalized_psbt(response.body, &wallet);
}

// -----------------------------------------------------------------------------
// Sweep co-signing: "prepare once" and "sign one".
// -----------------------------------------------------------------------------

/// Base64 for the PSBT magic plus an empty unsigned-tx record. It decodes, but
/// it is not a valid PSBT, so parsing fails.
pub(super) const MALFORMED_PSBT: &str = "cHNidP8BAAA=";

fn broadcaster_expecting(times: usize) -> MockTransactionBroadcaster {
    let mut broadcaster_mock = MockTransactionBroadcaster::new();
    broadcaster_mock
        .expect_broadcast()
        .times(times)
        .returning(|_, _, _| Ok(()));
    broadcaster_mock
}

/// An account whose original keyset (from the fixture) is now inactive and is
/// the sweep source, and whose active keyset (the sweep destination) is a new
/// keyset of `dest_protocol`.
pub(super) struct SweepTestAccount {
    pub(super) bootstrap: Bootstrap,
    pub(super) client: TestClient,
    pub(super) fixture: WalletFixture,
    keys: TestAuthenticationKeys,
    pub(super) source_keyset_id: KeysetId,
    pub(super) destination_keyset_id: KeysetId,
    destination_xpubs: (DescriptorPublicKey, DescriptorPublicKey),
}

/// Same account setup as `bypass_mobile_spend_limit_for_sweep_test`.
pub(super) async fn setup_sweep_test_account(
    overrides: GenServiceOverrides,
    source_protocol: WalletTestProtocol,
    dest_protocol: WalletTestProtocol,
) -> SweepTestAccount {
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router.clone()).await;

    let fixture = setup_fixture(&mut context, &client, &bootstrap.services, source_protocol).await;

    let keys = context
        .get_authentication_keys_for_account_id(&fixture.account.id)
        .expect("Keys not found");
    let source_keyset_id = fixture.account.active_keyset_id.clone();
    let (destination_keyset_id, destination_xpubs) = create_inactive_spending_keyset_for_account(
        &context,
        &client,
        &fixture.account.id,
        Network::BitcoinSignet,
        dest_protocol,
    )
    .await;

    let dest_backup = match dest_protocol {
        WalletTestProtocol::Legacy => DescriptorBackup::Legacy {
            keyset_id: destination_keyset_id.clone(),
            sealed_descriptor: Default::default(),
        },
        WalletTestProtocol::PrivateCcd => DescriptorBackup::Private {
            keyset_id: destination_keyset_id.clone(),
            sealed_descriptor: Default::default(),
            sealed_server_root_xpub: Default::default(),
        },
    };

    let response = client
        .update_descriptor_backups(
            &fixture.account.id.to_string(),
            &DescriptorBackupsSet {
                wrapped_ssek: vec![],
                descriptor_backups: vec![dest_backup],
            },
            Some(&keys),
        )
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    let response = client
        .rotate_to_spending_keyset(
            &fixture.account.id.to_string(),
            &destination_keyset_id.to_string(),
            &RotateSpendingKeysetRequest {},
            &keys,
        )
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    SweepTestAccount {
        bootstrap,
        client,
        fixture,
        keys,
        source_keyset_id,
        destination_keyset_id,
        destination_xpubs,
    }
}

// Characterization tests. They pin today's status and full response body on
// the sweep error paths that the prepare-once / sign-one split moves. They were
// added before the refactor and must not be edited by it.

#[rstest]
#[case::legacy_source(WalletTestProtocol::Legacy)]
#[case::private_source(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn sweep_malformed_psbt_characterization(#[case] protocol: WalletTestProtocol) {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let setup = setup_sweep_test_account(overrides, protocol, protocol).await;

    let response = setup
        .client
        .sign_transaction_with_keyset(
            &setup.fixture.account.id,
            &setup.source_keyset_id,
            &SignTransactionData {
                psbt: MALFORMED_PSBT.to_string(),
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
    assert_eq!(
        response.body_string,
        r#"{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"BAD_REQUEST","detail":"error in internal PSBT data structure"}]}"#
    );
}

#[tokio::test]
async fn sweep_private_to_legacy_characterization() {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(
        overrides,
        WalletTestProtocol::PrivateCcd,
        WalletTestProtocol::Legacy,
    )
    .await;

    // A well-formed sweep PSBT, so the only fault is the keyset combination.
    let psbt = build_sweep_psbt_for_protocol(
        &mut setup.fixture,
        SweepDestination::External(gen_external_wallet_address().address),
    );

    let response = setup
        .client
        .sign_transaction_with_keyset(
            &setup.fixture.account.id,
            &setup.source_keyset_id,
            &SignTransactionData {
                psbt: psbt.to_string(),
                ..Default::default()
            },
        )
        .await;

    assert_eq!(
        response.status_code,
        StatusCode::CONFLICT,
        "{}",
        response.body_string
    );
    assert_eq!(
        response.body_string,
        r#"{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CONFLICT","detail":"Conflicting keyset type"}]}"#
    );
}

#[tokio::test]
async fn sweep_unknown_keyset_characterization() {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router.clone()).await;
    let mut fixture = setup_fixture(
        &mut context,
        &client,
        &bootstrap.services,
        WalletTestProtocol::Legacy,
    )
    .await;

    // A well-formed sweep PSBT, so the only fault is the unknown keyset.
    let psbt = build_sweep_psbt_for_protocol(
        &mut fixture,
        SweepDestination::External(gen_external_wallet_address().address),
    );
    let unknown_keyset_id = KeysetId::gen().expect("Failed to generate keyset id");

    let response = client
        .sign_transaction_with_keyset(
            &fixture.account.id,
            &unknown_keyset_id,
            &SignTransactionData {
                psbt: psbt.to_string(),
                ..Default::default()
            },
        )
        .await;

    assert_eq!(
        response.status_code,
        StatusCode::INTERNAL_SERVER_ERROR,
        "{}",
        response.body_string
    );
    assert_eq!(
        response.body_string,
        format!(
            r#"{{"errors":[{{"category":"API_ERROR","code":"INTERNAL_SERVER_ERROR","detail":"Account doesn't have requested keyset: {unknown_keyset_id}"}}]}}"#
        )
    );
}

// Tests for prepare once / sign one.

fn assert_send_sync<T: Send + Sync>() {}

/// The prepared value can be shared across async tasks.
#[test]
fn prepared_sweep_is_send_and_sync() {
    assert_send_sync::<PreparedSweep>();
}

fn test_experimentation_claims(account_id: &AccountId) -> ExperimentationClaims {
    ExperimentationClaims {
        account_id: Some(account_id.to_string()),
        app_installation_id: None,
        app_version: None,
        firmware_version: None,
        os_type: None,
        os_version: None,
        device_region: None,
        hardware_type: None,
    }
}

/// Calls the public prepare function for a sweep from the setup's source
/// keyset and expects a value that can sign.
pub(super) async fn prepare_ready_sweep(setup: &SweepTestAccount) -> PreparedSweep {
    let services = &setup.bootstrap.services;
    let preparation = prepare_sweep(PrepareSweepInput {
        account_id: &setup.fixture.account.id,
        keyset_id: &setup.source_keyset_id,
        account_service: &services.account_service,
        privileged_action_service: &services.privileged_action_service,
        feature_flags_service: &services.feature_flags_service,
        experimentation_claims: &test_experimentation_claims(&setup.fixture.account.id),
        wsm_client: services.wsm_client.clone(),
        transaction_broadcaster: services.broadcaster.clone(),
        screener_service: services.screener_service.clone(),
    })
    .await
    .expect("prepare_sweep failed");

    match preparation {
        SweepPreparation::Ready(prepared) => *prepared,
        SweepPreparation::Pending(_) => panic!("expected a ready sweep, got Pending"),
    }
}

/// A sweep PSBT from the source fixture that pays the setup's destination
/// keyset. For a legacy destination it pays receive address `index`; for a
/// private (CCD) destination it pays the CCD sweep address, which is always
/// the first index.
pub(super) async fn destination_sweep_psbt(setup: &mut SweepTestAccount, index: u32) -> Psbt {
    destination_sweep_psbt_with_fee_overstating_inputs(setup, index, 5, 0).await
}

/// Like [`destination_sweep_psbt`], with the fee rate in sat/vB. A different
/// fee rate gives a different transaction, which is the only way to get more
/// than one distinct sweep to a private (CCD) destination.
pub(super) async fn destination_sweep_psbt_with_fee(
    setup: &mut SweepTestAccount,
    index: u32,
    sat_per_vb: u64,
) -> Psbt {
    destination_sweep_psbt_with_fee_overstating_inputs(setup, index, sat_per_vb, 0).await
}

/// Like [`destination_sweep_psbt`], with the first input's value raised by
/// `extra_input_sats` (see `build_sweep_psbt_for_protocol_with_fee_overstating_inputs`).
pub(super) async fn destination_sweep_psbt_overstating_inputs(
    setup: &mut SweepTestAccount,
    index: u32,
    extra_input_sats: u64,
) -> Psbt {
    destination_sweep_psbt_with_fee_overstating_inputs(setup, index, 5, extra_input_sats).await
}

/// Both of the above at once: the fee rate in sat/vB, and the first input's
/// value raised by `extra_input_sats` (zero leaves it alone).
pub(super) async fn destination_sweep_psbt_with_fee_overstating_inputs(
    setup: &mut SweepTestAccount,
    index: u32,
    sat_per_vb: u64,
    extra_input_sats: u64,
) -> Psbt {
    let account = setup
        .bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &setup.fixture.account.id,
        })
        .await
        .unwrap();
    let destination_keyset = account
        .spending_keysets
        .get(&setup.destination_keyset_id)
        .expect("destination keyset not found");

    match destination_keyset {
        SpendingKeyset::LegacyMultiSig(keyset) => {
            let descriptor_keyset: DescriptorKeyset = keyset.to_owned().into();
            // Unsynced: the address is derived from the descriptor alone.
            let wallet = descriptor_keyset
                .generate_wallet(false, &default_electrum_rpc_uris())
                .unwrap();
            build_sweep_psbt_for_protocol_with_fee_overstating_inputs(
                &mut setup.fixture,
                SweepDestination::External(
                    wallet.peek_address(KeychainKind::External, index).address,
                ),
                sat_per_vb,
                extra_input_sats,
            )
        }
        SpendingKeyset::PrivateMultiSig(keyset) => {
            assert_eq!(index, 0, "the CCD sweep address is always the first index");
            let (app_xpub, hw_xpub) = setup.destination_xpubs.clone();
            // Same steps as bypass_mobile_spend_limit_for_sweep_test.
            let server_root_xpub = predefined_server_root_xpub(keyset.network, keyset.server_pub);
            let server_dpub = {
                let unhardened_path = DerivationPath::from_str("m/84/1/0").unwrap();
                let derived_xpub = server_root_xpub
                    .derive_pub(&Secp256k1::new(), &unhardened_path)
                    .expect("derived server xpub");
                let origin = (server_root_xpub.fingerprint(), unhardened_path);
                DescriptorPublicKey::XPub(DescriptorXKey {
                    origin: Some(origin),
                    xkey: derived_xpub,
                    derivation_path: DerivationPath::default(),
                    wildcard: Wildcard::Unhardened,
                })
            };
            let descriptor_keyset = DescriptorKeyset::new(
                keyset.network.into(),
                app_xpub.clone(),
                hw_xpub.clone(),
                server_dpub,
            );
            let wallet = Wallet::create_single(
                descriptor_keyset
                    .receiving()
                    .into_multisig_descriptor()
                    .unwrap(),
            )
            .network(keyset.network.into())
            .create_wallet_no_persist()
            .unwrap();

            let sweep_address = wallet.peek_address(KeychainKind::External, 0).address;
            let destination =
                sweep_destination_for_ccd(app_xpub, hw_xpub, server_root_xpub, sweep_address);
            build_sweep_psbt_for_protocol_with_fee_overstating_inputs(
                &mut setup.fixture,
                destination,
                sat_per_vb,
                extra_input_sats,
            )
        }
    }
}

/// Creates a new keyset of `protocol` and makes it the active keyset.
///
/// Unlike `create_inactive_spending_keyset_for_account`, this keeps the
/// descriptor backups that are already stored, because the server only
/// accepts a backup set that is a superset of the stored one. That helper
/// replaces the set, which fails when the account already has a backup.
pub(super) async fn create_and_activate_keyset(
    setup: &SweepTestAccount,
    protocol: WalletTestProtocol,
) -> KeysetId {
    let account_id = &setup.fixture.account.id;
    let network = Network::BitcoinSignet;
    let (_, app_dpub) = create_descriptor_keys(network);
    let (_, hw_dpub) = create_descriptor_keys(network);

    let (keyset_id, backup) = match protocol {
        WalletTestProtocol::Legacy => {
            let response = setup
                .client
                .create_keyset(
                    &account_id.to_string(),
                    &CreateKeysetRequest {
                        spending: SpendingKeysetInput {
                            network: network.into(),
                            app: app_dpub,
                            hardware: hw_dpub,
                        },
                    },
                )
                .await;
            assert_eq!(
                response.status_code,
                StatusCode::OK,
                "{}",
                response.body_string
            );
            let keyset_id = response.body.unwrap().keyset_id;
            (
                keyset_id.clone(),
                DescriptorBackup::Legacy {
                    keyset_id,
                    sealed_descriptor: Default::default(),
                },
            )
        }
        WalletTestProtocol::PrivateCcd => {
            let (DescriptorPublicKey::XPub(app_xpub), DescriptorPublicKey::XPub(hw_xpub)) =
                (&app_dpub, &hw_dpub)
            else {
                panic!("Expected XPub descriptor");
            };
            let response = setup
                .client
                .create_keyset_v2(
                    &account_id.to_string(),
                    &SpendingKeysetInputV2 {
                        network: network.into(),
                        app_pub: app_xpub.xkey.public_key,
                        hardware_pub: hw_xpub.xkey.public_key,
                        hardware_attestation: None,
                    },
                )
                .await;
            assert_eq!(
                response.status_code,
                StatusCode::OK,
                "{}",
                response.body_string
            );
            let keyset_id = response.body.unwrap().keyset_id;
            (
                keyset_id.clone(),
                DescriptorBackup::Private {
                    keyset_id,
                    sealed_descriptor: Default::default(),
                    sealed_server_root_xpub: Default::default(),
                },
            )
        }
    };

    let account = setup
        .bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput { account_id })
        .await
        .unwrap();
    let mut backups = account.descriptor_backups_set.unwrap_or_default();
    backups.descriptor_backups.push(backup);

    let response = setup
        .client
        .update_descriptor_backups(&account_id.to_string(), &backups, Some(&setup.keys))
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    let response = setup
        .client
        .rotate_to_spending_keyset(
            &account_id.to_string(),
            &keyset_id.to_string(),
            &RotateSpendingKeysetRequest {},
            &setup.keys,
        )
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );

    keyset_id
}

/// After one prepare, several sign-one calls neither reload the account nor
/// broadcast. The active keyset is rotated after prepare; signing still uses
/// the destination that was active at prepare time. The calls run in
/// separate tokio tasks that share the prepared value through an `Arc`.
#[rstest]
#[case::legacy_to_legacy(WalletTestProtocol::Legacy, WalletTestProtocol::Legacy)]
#[case::private_to_private(WalletTestProtocol::PrivateCcd, WalletTestProtocol::PrivateCcd)]
#[case::legacy_to_private(WalletTestProtocol::Legacy, WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn sweep_prepare_once_sign_many(
    #[case] source_protocol: WalletTestProtocol,
    #[case] dest_protocol: WalletTestProtocol,
) {
    // sign_one must never broadcast.
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(overrides, source_protocol, dest_protocol).await;

    // Three PSBTs that pay the destination that is active at prepare time.
    let indexes: [u32; 3] = match dest_protocol {
        WalletTestProtocol::Legacy => [0, 1, 2],
        WalletTestProtocol::PrivateCcd => [0, 0, 0],
    };
    let mut psbts = Vec::new();
    for index in indexes {
        psbts.push(destination_sweep_psbt(&mut setup, index).await);
    }

    let prepared = prepare_ready_sweep(&setup).await;

    // Change the account after prepare. If sign_one loaded the account again,
    // it would see the new destination and reject the PSBTs.
    let new_active_keyset_id = create_and_activate_keyset(&setup, dest_protocol).await;
    let account = setup
        .bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &setup.fixture.account.id,
        })
        .await
        .unwrap();
    assert_eq!(account.active_keyset_id, new_active_keyset_id);
    assert_ne!(account.active_keyset_id, setup.destination_keyset_id);

    // tokio::spawn needs a Send + 'static future.
    let prepared = Arc::new(prepared);
    let handles: Vec<_> = psbts
        .iter()
        .cloned()
        .map(|psbt| {
            let prepared = prepared.clone();
            tokio::spawn(async move { prepared.sign_one(psbt).await })
        })
        .collect();

    for (psbt, handle) in psbts.iter().zip(handles) {
        let signed = handle
            .await
            .expect("sign_one task panicked")
            .expect("sign_one failed");
        let signed_psbt = signed.psbt();
        assert_eq!(
            signed_psbt.unsigned_tx.compute_txid(),
            psbt.unsigned_tx.compute_txid()
        );
        if source_protocol == WalletTestProtocol::Legacy {
            check_finalized_psbt(
                Some(SignTransactionResponse {
                    tx: signed_psbt.to_string(),
                }),
                &setup.fixture.wallet,
            );
        }
    }
}

/// Sign one returns one result per PSBT, a rejected PSBT does not stop the
/// ones after it, and the rejection is the error today's endpoint returns for
/// that PSBT.
#[tokio::test]
async fn sweep_sign_one_results_per_transaction() {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(
        overrides,
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;

    let good_first = destination_sweep_psbt(&mut setup, 0).await;
    let bad = build_sweep_psbt_for_protocol(
        &mut setup.fixture,
        SweepDestination::External(gen_external_wallet_address().address),
    );
    let good_last = destination_sweep_psbt(&mut setup, 1).await;
    let psbts = [good_first, bad, good_last];

    let prepared = prepare_ready_sweep(&setup).await;

    // Do not stop at the first error.
    let mut results = Vec::new();
    for psbt in &psbts {
        results.push(prepared.sign_one(psbt.clone()).await);
    }
    assert_eq!(results.len(), 3);
    let mut results = results.into_iter();

    let first = results
        .next()
        .unwrap()
        .expect("first PSBT should be signed");
    assert_eq!(
        first.psbt().unsigned_tx.compute_txid(),
        psbts[0].unsigned_tx.compute_txid()
    );

    let rejection = match results.next().unwrap() {
        Err(error) => error,
        Ok(_) => panic!("second PSBT pays an external address and must be rejected"),
    };
    match &rejection {
        SigningError::SpendRuleCheckFailed(errors) => assert!(
            errors.has_error(&SpendRuleCheckError::OutputsDontBelongToDestinationWallet),
            "{rejection}"
        ),
        other => panic!("expected SpendRuleCheckFailed, got {other:?}"),
    }

    let last = results
        .next()
        .unwrap()
        .expect("third PSBT should be signed");
    assert_eq!(
        last.psbt().unsigned_tx.compute_txid(),
        psbts[2].unsigned_tx.compute_txid()
    );

    // Same status and body as today's endpoint for the same PSBT.
    let response = ApiError::from(rejection).into_response();
    assert_eq!(response.status(), StatusCode::BAD_REQUEST);
    let body = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    let endpoint_response = setup
        .client
        .sign_transaction_with_keyset(
            &setup.fixture.account.id,
            &setup.source_keyset_id,
            &SignTransactionData {
                psbt: psbts[1].to_string(),
                ..Default::default()
            },
        )
        .await;
    assert_eq!(endpoint_response.status_code, StatusCode::BAD_REQUEST);
    assert_eq!(
        endpoint_response.body_string,
        String::from_utf8(body.to_vec()).unwrap()
    );
}

// No Electrum scan on sweeps.

/// An Electrum address that refuses connections, so any Electrum call fails.
const UNREACHABLE_ELECTRUM_URI: &str = "tcp://127.0.0.1:1";

/// The flags in `feature_flags/overrides/test.toml`, with the signet Electrum
/// URI pointed at an address that refuses connections. The override replaces
/// test.toml, so every entry is listed.
pub(super) fn flags_with_unreachable_signet_electrum() -> HashMap<String, String> {
    HashMap::from([
        (
            "electrum-rpc-uri-mainnet".to_string(),
            "ssl://electrum.blockstream.info:50002".to_string(),
        ),
        (
            "electrum-rpc-uri-testnet".to_string(),
            "ssl://electrum.blockstream.info:60002".to_string(),
        ),
        (
            "electrum-rpc-uri-signet".to_string(),
            UNREACHABLE_ELECTRUM_URI.to_string(),
        ),
        (
            "f8e-is-using-cash-exchange-rate-provider".to_string(),
            "false".to_string(),
        ),
        ("f8e-social-recovery-enable".to_string(), "true".to_string()),
        ("f8e-mobile-pay-enabled".to_string(), "true".to_string()),
        (
            "f8e-transaction-verification-enabled".to_string(),
            "true".to_string(),
        ),
        (
            "f8e-purchase-partner-blocklist".to_string(),
            "SignetFaucet,TestnetFaucet".to_string(),
        ),
        (
            "f8e-request-logging-enabled".to_string(),
            "false".to_string(),
        ),
        (
            "f8e-mobile-pay-change-cap-enabled".to_string(),
            "true".to_string(),
        ),
        (
            "f8e-mobile-pay-change-cap-usd".to_string(),
            "500000".to_string(),
        ),
    ])
}

/// The sweep endpoint returns the signed PSBT and does not broadcast it: the
/// app broadcasts every sweep transaction itself. The broadcaster expects zero
/// calls, so a broadcast fails the test.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private_ccd(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn sweep_endpoint_signs_without_broadcasting(#[case] protocol: WalletTestProtocol) {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(overrides, protocol, protocol).await;

    let psbt = destination_sweep_psbt(&mut setup, 0).await;
    let response = setup
        .client
        .sign_transaction_with_keyset(
            &setup.fixture.account.id,
            &setup.source_keyset_id,
            &SignTransactionData {
                psbt: psbt.to_string(),
                ..Default::default()
            },
        )
        .await;

    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );
    let body = response.body.expect("response body");
    let signed_psbt = Psbt::from_str(&body.tx).expect("signed psbt");
    assert_eq!(
        signed_psbt.unsigned_tx.compute_txid(),
        psbt.unsigned_tx.compute_txid()
    );
    check_finalized_psbt(Some(body), &setup.fixture.wallet);
}

/// A legacy-to-legacy sweep signs when Electrum cannot be reached, through the
/// endpoint and through prepare once / sign one. Before the scan was removed,
/// the destination wallet was synced with Electrum and this failed.
#[tokio::test]
async fn legacy_sweep_signs_without_electrum() {
    // Neither the endpoint nor sign_one broadcasts.
    let overrides = GenServiceOverrides::new()
        .feature_flags(flags_with_unreachable_signet_electrum())
        .broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(
        overrides,
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;

    // The server really is pointed at the unreachable Electrum address.
    let claims = test_experimentation_claims(&setup.fixture.account.id);
    let rpc_uris = generate_electrum_rpc_uris(
        &setup.bootstrap.services.feature_flags_service,
        claims.account_context_key().ok(),
    );
    assert_eq!(rpc_uris.signet, UNREACHABLE_ELECTRUM_URI);
    let rpc_uris =
        generate_electrum_rpc_uris(&setup.bootstrap.services.feature_flags_service, None);
    assert_eq!(rpc_uris.signet, UNREACHABLE_ELECTRUM_URI);

    // Through the endpoint.
    let psbt = destination_sweep_psbt(&mut setup, 0).await;
    let response = setup
        .client
        .sign_transaction_with_keyset(
            &setup.fixture.account.id,
            &setup.source_keyset_id,
            &SignTransactionData {
                psbt: psbt.to_string(),
                ..Default::default()
            },
        )
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );
    check_finalized_psbt(response.body, &setup.fixture.wallet);

    // Through prepare once / sign one.
    let psbt = destination_sweep_psbt(&mut setup, 1).await;
    let prepared = prepare_ready_sweep(&setup).await;
    let signed = prepared
        .sign_one(psbt.clone())
        .await
        .expect("sign_one failed");
    let signed_psbt = signed.psbt();
    assert_eq!(
        signed_psbt.unsigned_tx.compute_txid(),
        psbt.unsigned_tx.compute_txid()
    );
    check_finalized_psbt(
        Some(SignTransactionResponse {
            tx: signed_psbt.to_string(),
        }),
        &setup.fixture.wallet,
    );
}

// -----------------------------------------------------------------------------
// Sweep fee limit and the factory's sweep branch.
// -----------------------------------------------------------------------------

/// Added to the first input's value to push a sweep far above 25,000 sat/vB
/// (`Psbt::DEFAULT_MAX_FEE_RATE`): 1 BTC over a transaction of a few hundred
/// vbytes. The server refuses a signed sweep above that rate. This is the only
/// fee limit on a sweep.
pub(super) const OVERSTATED_INPUT_SATS: u64 = 100_000_000;

async fn post_sweep(setup: &SweepTestAccount, psbt: &Psbt) -> Response<SignTransactionResponse> {
    setup
        .client
        .sign_transaction_with_keyset(
            &setup.fixture.account.id,
            &setup.source_keyset_id,
            &SignTransactionData {
                psbt: psbt.to_string(),
                ..Default::default()
            },
        )
        .await
}

/// A sweep that pays more than 25,000 sat/vB is refused with a 500 and no
/// signed PSBT, and an ordinary sweep still signs.
/// The broadcaster expects zero calls: the server never broadcasts a sweep.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private_ccd(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn sweep_endpoint_refuses_fee_rate_above_limit(#[case] protocol: WalletTestProtocol) {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(overrides, protocol, protocol).await;

    let high_fee_psbt =
        destination_sweep_psbt_overstating_inputs(&mut setup, 0, OVERSTATED_INPUT_SATS).await;
    let response = post_sweep(&setup, &high_fee_psbt).await;

    assert_eq!(
        response.status_code,
        StatusCode::INTERNAL_SERVER_ERROR,
        "{}",
        response.body_string
    );
    assert!(response.body.is_none(), "no signed PSBT may be returned");
    assert_eq!(
        response.body_string,
        r#"{"errors":[{"category":"API_ERROR","code":"INTERNAL_SERVER_ERROR","detail":"The signed sweep transaction cannot be extracted from the PSBT"}]}"#
    );
    // The error carries no transaction and no address.
    let unsigned_tx = &high_fee_psbt.unsigned_tx;
    assert!(!response
        .body_string
        .contains(&unsigned_tx.compute_txid().to_string()));
    assert!(!response.body_string.contains(&high_fee_psbt.to_string()));
    for output in &unsigned_tx.output {
        let address = Address::from_script(&output.script_pubkey, BdkNetwork::Signet)
            .expect("sweep output address");
        assert!(!response.body_string.contains(&address.to_string()));
    }

    // An ordinary sweep signs.
    let ordinary_psbt = destination_sweep_psbt(&mut setup, 0).await;
    let response = post_sweep(&setup, &ordinary_psbt).await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );
    let body = response.body.expect("response body");
    assert_eq!(
        Psbt::from_str(&body.tx)
            .expect("signed psbt")
            .unsigned_tx
            .compute_txid(),
        ordinary_psbt.unsigned_tx.compute_txid()
    );
    check_finalized_psbt(Some(body), &setup.fixture.wallet);
}

/// Prepare once / sign one, the path a batch caller uses, applies the same
/// fee limit and returns the same error.
#[tokio::test]
async fn sweep_sign_one_refuses_fee_rate_above_limit() {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(
        overrides,
        WalletTestProtocol::PrivateCcd,
        WalletTestProtocol::PrivateCcd,
    )
    .await;
    let high_fee_psbt =
        destination_sweep_psbt_overstating_inputs(&mut setup, 0, OVERSTATED_INPUT_SATS).await;
    let ordinary_psbt = destination_sweep_psbt(&mut setup, 0).await;

    let prepared = prepare_ready_sweep(&setup).await;

    let error = prepared
        .sign_one(high_fee_psbt)
        .await
        .err()
        .expect("a sweep above the fee limit must not be signed");
    assert!(
        matches!(error, SigningError::SweepNotExtractable),
        "{error:?}"
    );
    // One refused sweep does not stop the next one.
    prepared
        .sign_one(ordinary_psbt)
        .await
        .expect("an ordinary sweep signs");
}

async fn construct_strategy_for(
    factory: &SigningStrategyFactory,
    account: &FullAccount,
    keyset_id: &KeysetId,
    psbt: &Psbt,
) -> Result<Box<dyn SigningStrategy>, SigningError> {
    factory
        .construct_strategy(
            account,
            MobilePayConfig {
                use_local_currency_exchange: true,
                wik_pub_key: account.hardware_auth_pubkey,
                change_commitment_enforcement: Default::default(),
            },
            keyset_id,
            psbt.clone(),
            None,
            &default_electrum_rpc_uris(),
            None,
        )
        .await
}

/// `construct_strategy` builds Mobile Pay strategies for the active keyset only.
/// A non-active keyset is a sweep and must go through `prepare_sweep`.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private_ccd(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn construct_strategy_refuses_a_sweep(#[case] protocol: WalletTestProtocol) {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(overrides, protocol, protocol).await;
    let psbt = destination_sweep_psbt(&mut setup, 0).await;

    let services = &setup.bootstrap.services;
    let account = services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &setup.fixture.account.id,
        })
        .await
        .unwrap();
    assert_ne!(account.active_keyset_id, setup.source_keyset_id);
    let factory = SigningStrategyFactory::new(
        SigningProcessor::new(
            Arc::new(services.wsm_client.clone()),
            services.feature_flags_service.clone(),
            services.broadcaster.clone(),
        ),
        services.screener_service.clone(),
        services.exchange_rate_service.clone(),
        services.daily_spend_record_service.clone(),
        services.signed_psbt_cache_service.clone(),
        services.feature_flags_service.clone(),
    );
    let error = construct_strategy_for(&factory, &account, &setup.source_keyset_id, &psbt)
        .await
        .err()
        .expect("a sweep must not build a signing strategy");
    assert!(
        matches!(error, SigningError::SweepRequiresPrepareSweep),
        "{error:?}"
    );
    assert!(error.to_string().contains("prepare_sweep"));
    assert_eq!(
        ApiError::from(error).into_response().status(),
        StatusCode::INTERNAL_SERVER_ERROR
    );

    // The active keyset does not hit the sweep branch. The strategy can still
    // fail for other reasons, because this PSBT is a sweep, not a Mobile Pay
    // spend.
    let active_result =
        construct_strategy_for(&factory, &account, &account.active_keyset_id, &psbt).await;
    assert!(
        !matches!(active_result, Err(SigningError::SweepRequiresPrepareSweep)),
        "the active keyset must not be treated as a sweep"
    );
}

// -----------------------------------------------------------------------------
// The active keyset is checked again before a signed sweep is returned.
// -----------------------------------------------------------------------------

/// The route signs through `sign_sweep_for_account`, the one function that
/// releases a sweep signature. The account rotates after prepare, so the
/// prepared sweep still holds the old destination. A request cannot be paused
/// inside the route, so the test calls the same function the route calls. If
/// the keyset check were removed from it, this test would fail.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private_ccd(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn sweep_is_refused_when_the_active_keyset_changed_while_signing(
    #[case] protocol: WalletTestProtocol,
) {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(overrides, protocol, protocol).await;
    let psbt = destination_sweep_psbt(&mut setup, 0).await;
    let account_service = &setup.bootstrap.services.account_service;
    let account_id = &setup.fixture.account.id;

    let prepared = prepare_ready_sweep(&setup).await;
    assert_eq!(
        prepared.destination_keyset_id(),
        Some(&setup.destination_keyset_id)
    );

    // Nothing has changed yet: the sweep is signed and returned.
    let signed = sign_sweep_for_account(account_service, account_id, &prepared, psbt.clone())
        .await
        .expect("the destination is still active");
    assert_eq!(
        signed.unsigned_tx.compute_txid(),
        psbt.unsigned_tx.compute_txid()
    );

    // The account rotates after prepare.
    let new_active_keyset_id = create_and_activate_keyset(&setup, protocol).await;
    assert_ne!(new_active_keyset_id, setup.destination_keyset_id);

    let error = sign_sweep_for_account(account_service, account_id, &prepared, psbt.clone())
        .await
        .expect_err("the destination is no longer active");
    assert!(
        matches!(error, SignTransactionError::ActiveKeysetChanged),
        "{error:?}"
    );

    // What the route answers instead of the signed PSBT.
    let response = error.into_response();
    assert_eq!(response.status(), StatusCode::CONFLICT);
    let body = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    let body = String::from_utf8(body.to_vec()).unwrap();
    assert_eq!(
        body,
        r#"{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"ACTIVE_KEYSET_CHANGED","detail":"The account's active keyset changed while signing; prepare the sweep again"}]}"#
    );
    assert!(!body.contains(&signed.to_string()));
    assert!(!body.contains("\"tx\""));

    // The check on its own gives the same answer.
    assert!(matches!(
        ensure_destination_still_active(account_service, account_id, &prepared).await,
        Err(SignTransactionError::ActiveKeysetChanged)
    ));
}

/// If the account cannot be read, the check fails closed: it returns the
/// account error, so the route does not return the signature.
#[tokio::test]
async fn sweep_destination_check_fails_closed_when_the_account_read_fails() {
    let overrides = GenServiceOverrides::new().broadcaster(Arc::new(broadcaster_expecting(0)));
    let mut setup = setup_sweep_test_account(
        overrides,
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;
    let prepared = prepare_ready_sweep(&setup).await;
    let unknown_account_id = AccountId::gen().unwrap();

    let psbt = destination_sweep_psbt(&mut setup, 0).await;
    let error = sign_sweep_for_account(
        &setup.bootstrap.services.account_service,
        &unknown_account_id,
        &prepared,
        psbt,
    )
    .await
    .expect_err("an account that cannot be read must not pass");

    let SignTransactionError::Api(api_error) = error else {
        panic!("expected the account error, got {error:?}");
    };
    assert_eq!(
        api_error.into_response().status(),
        StatusCode::NOT_FOUND,
        "the account error is returned unchanged"
    );
}
