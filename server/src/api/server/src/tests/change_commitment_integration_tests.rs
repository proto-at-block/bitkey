use account::service::{tests::TestAuthenticationKeys, FetchAccountInput};
use action_proof::{build_payload, compute_token_binding, Action};
use authn_authz::test_utils::sign_action_proof;
use axum::{body::Body, Router};
use http::{request::Builder, Request, StatusCode};
use http_body_util::BodyExt;
use onboarding::change_commitment::{
    RegisterChangeCommitmentRequest, RegisterChangeCommitmentResponse,
};
use serde_json::{json, Value};
use tower::ServiceExt;
use types::account::{
    bitcoin::Network,
    entities::{Account, FullAccount, HardwareType},
    identifiers::KeysetId,
    keys::FullAccountAuthKeys,
};
use types::authn_authz::cognito::CognitoUser;
use userpool::test_utils::get_test_access_token_for_cognito_user;

use super::lib::{create_full_account, create_full_account_v2, create_new_authkeys};
use crate::{test_utils::AuthenticatedRequest, Bootstrap};

mod cross_layer;

async fn setup(
    hardware_type: HardwareType,
    private: bool,
) -> (Bootstrap, FullAccount, TestAuthenticationKeys) {
    setup_with_overrides(
        hardware_type,
        private,
        crate::GenServiceOverrides::default(),
    )
    .await
}

async fn setup_with_overrides(
    hardware_type: HardwareType,
    private: bool,
    overrides: crate::GenServiceOverrides,
) -> (Bootstrap, FullAccount, TestAuthenticationKeys) {
    let (mut context, bootstrap) = super::gen_services_with_overrides(overrides).await;
    let keys = create_new_authkeys(&mut context);
    let auth = FullAccountAuthKeys {
        hardware_type,
        ..keys.clone().into()
    };
    let account = if private {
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
    let account = bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account.id,
        })
        .await
        .unwrap();
    (bootstrap, account, keys)
}

fn body(root: &str, start: u32, end: u32) -> RegisterChangeCommitmentRequest {
    RegisterChangeCommitmentRequest {
        root: root.repeat(32),
        range_start: start,
        range_end: end,
        leaf_version: 1,
    }
}

fn builder(account: &FullAccount, keyset: &KeysetId) -> Builder {
    Request::builder()
        .method("POST")
        .uri(format!(
            "/api/accounts/{}/keysets/{keyset}/change-commitment",
            account.id
        ))
        .header("content-type", "application/json")
}

async fn send(
    router: &Router,
    builder: Builder,
    body: &impl serde::Serialize,
) -> (StatusCode, Value) {
    let response = router
        .clone()
        .oneshot(
            builder
                .body(Body::from(serde_json::to_vec(body).unwrap()))
                .unwrap(),
        )
        .await
        .unwrap();
    let status = response.status();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    let value = serde_json::from_slice(&bytes)
        .unwrap_or_else(|_| json!({"raw": String::from_utf8_lossy(&bytes)}));
    (status, value)
}

fn proof_header(
    request: &RegisterChangeCommitmentRequest,
    keyset: &KeysetId,
    token: &str,
    nonce: &str,
    keys: &TestAuthenticationKeys,
    app: bool,
    hw: bool,
    action: Action,
) -> String {
    let eid = keyset.to_string();
    let range = format!("{}..{}", request.range_start, request.range_end);
    let lv = request.leaf_version.to_string();
    let tb = compute_token_binding(token);
    let payload = build_payload(
        action,
        None,
        &[
            ("eid", &eid),
            ("lv", &lv),
            ("n", nonce),
            ("range", &range),
            ("root", &request.root),
            ("tb", &tb),
        ],
    )
    .unwrap();
    let mut signatures = Vec::new();
    if app {
        signatures.push(sign_action_proof(&payload, keys.app.secret_key));
    }
    if hw {
        signatures.push(sign_action_proof(&payload, keys.hw.secret_key));
    }
    json!({"version": 1, "signatures": signatures, "nonce": nonce}).to_string()
}

fn w3_builder(account: &FullAccount, token: &str, header: &str) -> Builder {
    builder(account, &account.active_keyset_id)
        .header("Authorization", format!("Bearer {token}"))
        .header("Action-Proof", header)
}

async fn current(
    bootstrap: &Bootstrap,
    account: &FullAccount,
) -> types::account::spending::ChangeCommitment {
    bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account.id,
        })
        .await
        .unwrap()
        .active_spending_keyset()
        .unwrap()
        .optional_private_multi_sig()
        .unwrap()
        .change_commitment
        .clone()
        .unwrap()
}

#[tokio::test]
async fn change_commitment_w1_requires_both_factors_and_allows_coverage_above_m() {
    let (bootstrap, account, keys) = setup(HardwareType::W1, true).await;
    let client = super::requests::axum::TestClient::new(bootstrap.router.clone()).await;
    let before = client.get_account_keysets(&account.id.to_string()).await;
    assert_eq!(before.status_code, StatusCode::OK);
    let before = serde_json::from_str::<Value>(&before.body_string).unwrap();
    assert_eq!(before["keysets"][0]["change_commitment"], Value::Null);
    assert!(before["keysets"][0].get("max_change_index").is_none());
    let request = body("ab", 950, 1950);
    for (app, hw) in [(true, false), (false, true), (false, false)] {
        let auth = builder(&account, &account.active_keyset_id).authenticated(
            &account.id,
            app.then_some(keys.app.secret_key),
            hw.then_some(keys.hw.secret_key),
        );
        assert_eq!(
            send(&bootstrap.router, auth, &request).await.0,
            StatusCode::FORBIDDEN
        );
    }
    let auth = builder(&account, &account.active_keyset_id).authenticated(
        &account.id,
        Some(keys.app.secret_key),
        Some(keys.hw.secret_key),
    );
    let (status, first) = send(&bootstrap.router, auth, &request).await;
    assert_eq!(status, StatusCode::OK, "{first}");
    let response: RegisterChangeCommitmentResponse = serde_json::from_value(first).unwrap();
    assert_eq!(
        current(&bootstrap, &account).await,
        response.change_commitment
    );
    // Replacement can shrink/move the range, including entirely beyond M.
    let replacement = body("cd", 11000, 11000 + 8192);
    let auth = builder(&account, &account.active_keyset_id).authenticated(
        &account.id,
        Some(keys.app.secret_key),
        Some(keys.hw.secret_key),
    );
    let (status, second) = send(&bootstrap.router, auth, &replacement).await;
    assert_eq!(status, StatusCode::OK, "{second}");
    assert!(second.get("max_change_index").is_none());
    assert_eq!(current(&bootstrap, &account).await.root, replacement.root);
    let read = client.get_account_keysets(&account.id.to_string()).await;
    let read: Value = serde_json::from_str(&read.body_string).unwrap();
    assert_eq!(
        read["keysets"][0]["change_commitment"],
        second["change_commitment"]
    );
    assert!(read["keysets"][0].get("max_change_index").is_none());
}

#[tokio::test]
async fn change_commitment_w3_binds_action_path_body_nonce_and_token() {
    let (bootstrap, account, keys) = setup(HardwareType::W3, true).await;
    let request = body("ab", 0, 10);
    let token = get_test_access_token_for_cognito_user(&CognitoUser::App(account.id.clone()));
    let nonce = format!("{:02x}", 1);
    let header = proof_header(
        &request,
        &account.active_keyset_id,
        &token,
        &nonce,
        &keys,
        true,
        true,
        Action::RegisterChangeCommitment,
    );
    for changed in [body("cd", 0, 10), body("ab", 1, 10), body("ab", 0, 11)] {
        assert_eq!(
            send(
                &bootstrap.router,
                w3_builder(&account, &token, &header),
                &changed
            )
            .await
            .0,
            StatusCode::FORBIDDEN
        );
    }
    let mut signed_version = request.clone();
    signed_version.leaf_version = 2;
    let version_header = proof_header(
        &signed_version,
        &account.active_keyset_id,
        &token,
        &nonce,
        &keys,
        true,
        true,
        Action::RegisterChangeCommitment,
    );
    assert_eq!(
        send(
            &bootstrap.router,
            w3_builder(&account, &token, &version_header),
            &request
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    let wrong_keyset: KeysetId = KeysetId::gen().unwrap();
    let keyset_header = proof_header(
        &request,
        &wrong_keyset,
        &token,
        &nonce,
        &keys,
        true,
        true,
        Action::RegisterChangeCommitment,
    );
    assert_eq!(
        send(
            &bootstrap.router,
            w3_builder(&account, &token, &keyset_header),
            &request
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    let wrong_token_header = proof_header(
        &request,
        &account.active_keyset_id,
        "different.jwt",
        &nonce,
        &keys,
        true,
        true,
        Action::RegisterChangeCommitment,
    );
    assert_eq!(
        send(
            &bootstrap.router,
            w3_builder(&account, &token, &wrong_token_header),
            &request
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    let mut changed_nonce: Value = serde_json::from_str(&header).unwrap();
    changed_nonce["nonce"] = json!(format!("{:02x}", 2));
    assert_eq!(
        send(
            &bootstrap.router,
            w3_builder(&account, &token, &changed_nonce.to_string()),
            &request
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    for (app, hw) in [(true, false), (false, true), (false, false)] {
        let header = proof_header(
            &request,
            &account.active_keyset_id,
            &token,
            &nonce,
            &keys,
            app,
            hw,
            Action::RegisterChangeCommitment,
        );
        assert_eq!(
            send(
                &bootstrap.router,
                w3_builder(&account, &token, &header),
                &request
            )
            .await
            .0,
            StatusCode::FORBIDDEN
        );
    }
    let wrong_action_header = proof_header(
        &request,
        &account.active_keyset_id,
        &token,
        &nonce,
        &keys,
        true,
        true,
        Action::RotateSpendingKeyset,
    );
    assert_eq!(
        send(
            &bootstrap.router,
            w3_builder(&account, &token, &wrong_action_header),
            &request
        )
        .await
        .0,
        StatusCode::FORBIDDEN
    );
    let legacy = builder(&account, &account.active_keyset_id).authenticated(
        &account.id,
        Some(keys.app.secret_key),
        Some(keys.hw.secret_key),
    );
    assert_eq!(
        send(&bootstrap.router, legacy, &request).await.0,
        StatusCode::FORBIDDEN
    );
    let (status, value) = send(
        &bootstrap.router,
        w3_builder(&account, &token, &header),
        &request,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{value}");
}

#[tokio::test]
async fn change_commitment_replay_returns_cached_success_without_restoring_old_root() {
    let (bootstrap, account, keys) = setup(HardwareType::W3, true).await;
    let token = get_test_access_token_for_cognito_user(&CognitoUser::App(account.id.clone()));
    let first = body("ab", 0, 10);
    let second = body("cd", 10, 20);
    let nonce = format!("{:02x}", 0);
    let first_header = proof_header(
        &first,
        &account.active_keyset_id,
        &token,
        &nonce,
        &keys,
        true,
        true,
        Action::RegisterChangeCommitment,
    );
    let second_header = proof_header(
        &second,
        &account.active_keyset_id,
        &token,
        &nonce,
        &keys,
        true,
        true,
        Action::RegisterChangeCommitment,
    );
    let (status, original) = send(
        &bootstrap.router,
        w3_builder(&account, &token, &first_header),
        &first,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{original}");
    let (status, replaced) = send(
        &bootstrap.router,
        w3_builder(&account, &token, &second_header),
        &second,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{replaced}");
    let (status, replayed) = send(
        &bootstrap.router,
        w3_builder(&account, &token, &first_header),
        &first,
    )
    .await;
    assert_eq!(status, StatusCode::OK, "{replayed}");
    assert_eq!(replayed, original);
    assert_eq!(current(&bootstrap, &account).await.root, second.root);
}

#[tokio::test]
async fn change_commitment_rejects_other_account_legacy_and_unknown_keysets() {
    let (bootstrap, account, keys) = setup(HardwareType::W1, false).await;
    let request = body("ab", 0, 10);
    let auth = builder(&account, &account.active_keyset_id).authenticated(
        &account.id,
        Some(keys.app.secret_key),
        Some(keys.hw.secret_key),
    );
    assert_eq!(
        send(&bootstrap.router, auth, &request).await.0,
        StatusCode::BAD_REQUEST
    );
    let missing: KeysetId = KeysetId::gen().unwrap();
    let auth = builder(&account, &missing).authenticated(
        &account.id,
        Some(keys.app.secret_key),
        Some(keys.hw.secret_key),
    );
    assert_eq!(
        send(&bootstrap.router, auth, &request).await.0,
        StatusCode::NOT_FOUND
    );
    let mut wrong_account = account.clone();
    wrong_account.id = "urn:wallet-account:000000000000000000000000001"
        .parse()
        .unwrap();
    let auth = builder(&wrong_account, &account.active_keyset_id).authenticated(
        &account.id,
        Some(keys.app.secret_key),
        Some(keys.hw.secret_key),
    );
    assert_eq!(
        send(&bootstrap.router, auth, &request).await.0,
        StatusCode::UNAUTHORIZED
    );
}

#[tokio::test]
async fn change_commitment_concurrent_replacements_use_conditional_account_update() {
    let (bootstrap, account, keys) = setup(HardwareType::W3, true).await;
    let token = get_test_access_token_for_cognito_user(&CognitoUser::App(account.id.clone()));
    let requests = [body("ab", 0, 10), body("cd", 10, 20)];
    let nonce = format!("{:02x}", 0);
    let headers = requests.each_ref().map(|r| {
        proof_header(
            r,
            &account.active_keyset_id,
            &token,
            &nonce,
            &keys,
            true,
            true,
            Action::RegisterChangeCommitment,
        )
    });
    let (a, b) = tokio::join!(
        send(
            &bootstrap.router,
            w3_builder(&account, &token, &headers[0]),
            &requests[0]
        ),
        send(
            &bootstrap.router,
            w3_builder(&account, &token, &headers[1]),
            &requests[1]
        )
    );
    assert!([a.0, b.0].contains(&StatusCode::OK), "{a:?} {b:?}");
    for status in [a.0, b.0] {
        assert!(matches!(status, StatusCode::OK | StatusCode::CONFLICT));
    }
    let active = current(&bootstrap, &account).await;
    assert!([requests[0].root.clone(), requests[1].root.clone()].contains(&active.root));
    // A stale snapshot cannot write another account field over the winner either.
    assert!(!bootstrap
        .services
        .account_repository
        .persist_with_replay_receipt(&Account::Full(account), None)
        .await
        .unwrap());
}

#[tokio::test]
async fn change_commitment_transaction_rolls_back_both_sides_on_conflict() {
    let (bootstrap, original, _) = setup(HardwareType::W3, true).await;
    let repository = &bootstrap.services.account_repository;
    let replay = &bootstrap.services.anti_replay_repository;
    let hash = format!("test-registration-{}", original.id);
    let receipt = replay
        .receipt_write(&hash, 9_999_999_999, "test", "{}")
        .await
        .unwrap();
    let mut first = original.clone();
    let types::account::spending::SpendingKeyset::PrivateMultiSig(private) = first
        .spending_keysets
        .get_mut(&first.active_keyset_id)
        .unwrap()
    else {
        panic!("private fixture");
    };
    private.change_commitment = Some(types::account::spending::ChangeCommitment {
        root: "ab".repeat(32),
        range_start: 0,
        range_end: 10,
        leaf_version: 1,
        registered_at: time::OffsetDateTime::now_utc(),
    });
    assert!(repository
        .persist_with_replay_receipt(&Account::Full(first), Some(receipt))
        .await
        .unwrap());
    let current_account = bootstrap
        .services
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &original.id,
        })
        .await
        .unwrap();
    // A duplicate receipt cannot mutate even a fresh version of the account.
    let mut attempted = current_account.clone();
    let types::account::spending::SpendingKeyset::PrivateMultiSig(private) = attempted
        .spending_keysets
        .get_mut(&attempted.active_keyset_id)
        .unwrap()
    else {
        panic!("private fixture");
    };
    private.change_commitment.as_mut().unwrap().root = "cd".repeat(32);
    let duplicate = replay
        .receipt_write(&hash, 9_999_999_999, "test", "{}")
        .await
        .unwrap();
    assert!(!repository
        .persist_with_replay_receipt(&Account::Full(attempted), Some(duplicate))
        .await
        .unwrap());
    assert_eq!(current(&bootstrap, &original).await.root, "ab".repeat(32));
    // A stale account version cannot burn a fresh proof's receipt.
    let other_hash = format!("other-{hash}");
    let other_receipt = replay
        .receipt_write(&other_hash, 9_999_999_999, "test", "{}")
        .await
        .unwrap();
    assert!(!repository
        .persist_with_replay_receipt(&Account::Full(original), Some(other_receipt))
        .await
        .unwrap());
    assert!(replay.exists(&other_hash).await.unwrap().is_none());
}
