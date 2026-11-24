//! Tests for the batch sign-transactions endpoint, against the real WSM.
//!
//! The endpoint never broadcasts, so every test builds the server with a
//! broadcaster that fails the test when it is called. The sweep setup and PSBT
//! helpers are the ones the single-transaction sweep tests use.

use std::{
    collections::{HashMap, HashSet},
    str::FromStr,
    sync::Arc,
};

use axum::response::IntoResponse;
use bdk_utils::{
    bdk::bitcoin::{
        bip32::{Xpriv as ExtendedPrivKey, Xpub as ExtendedPubKey},
        ecdsa,
        key::Secp256k1,
        psbt::Psbt,
        secp256k1::Message,
        Address, Network as BdkNetwork, PublicKey,
    },
    error::BdkUtilError,
    ElectrumRpcUris, TransactionBroadcasterTrait,
};
use http::{HeaderMap, HeaderValue, StatusCode};
use mobile_pay::{
    routes::{SignTransactionData, SignTransactionResponse},
    sign_transactions::{
        sign_page, RejectionCode, SignTransactionsError, SignTransactionsRequest,
        SignTransactionsResponse, TransactionOutcome, TransactionResult,
    },
};
use mockall::mock;
use onboarding::routes_v2::CreateAccountRequestV2;
use rstest::rstest;
use types::{
    account::{
        entities::{
            v2::{FullAccountAuthKeysInputV2, HardwareAttestation, SpendingKeysetInputV2},
            HardwareType,
        },
        identifiers::{AccountId, KeysetId},
    },
    privileged_action::{
        router::{generic::PrivilegedActionResponse, AuthorizationStrategyDiscriminants},
        shared::PrivilegedActionType,
    },
};

use crate::tests::lib::wallet_protocol::{
    build_sweep_psbt_for_protocol, check_finalized_psbt, SweepDestination, WalletTestProtocol,
};
use crate::tests::lib::{create_new_authkeys, create_pubkey, gen_external_wallet_address};
use crate::tests::requests::axum::TestClient;
use crate::tests::requests::Response;
use crate::tests::transaction_integration_tests::{
    create_and_activate_keyset, destination_sweep_psbt, destination_sweep_psbt_overstating_inputs,
    destination_sweep_psbt_with_fee, flags_with_unreachable_signet_electrum, prepare_ready_sweep,
    setup_sweep_test_account, SweepTestAccount, MALFORMED_PSBT, OVERSTATED_INPUT_SATS,
};
use crate::tests::{gen_services_with_overrides, GenServiceOverrides, TestContext};
use crate::Bootstrap;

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

/// A broadcaster that fails the test if it is called: the endpoint never
/// broadcasts.
fn never_broadcasts() -> MockTransactionBroadcaster {
    let mut broadcaster = MockTransactionBroadcaster::new();
    broadcaster.expect_broadcast().times(0);
    broadcaster
}

fn never_broadcasting_overrides() -> GenServiceOverrides {
    GenServiceOverrides::new().broadcaster(Arc::new(never_broadcasts()))
}

fn page(psbts: &[&str]) -> SignTransactionsRequest {
    SignTransactionsRequest {
        psbts: psbts.iter().map(|psbt| psbt.to_string()).collect(),
    }
}

/// Posts a page from the setup's source keyset.
async fn post_page(
    setup: &SweepTestAccount,
    request: &SignTransactionsRequest,
) -> Response<PrivilegedActionResponse<SignTransactionsResponse>> {
    setup
        .client
        .sign_transactions_with_keyset(&setup.fixture.account.id, &setup.source_keyset_id, request)
        .await
}

fn completed_results(
    response: Response<PrivilegedActionResponse<SignTransactionsResponse>>,
) -> Vec<TransactionResult> {
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );
    match response.body.expect("response body") {
        PrivilegedActionResponse::Completed(response) => response.results,
        PrivilegedActionResponse::Pending(_) => panic!("expected a completed page, got Pending"),
    }
}

/// Posts a page that is expected to complete and returns its results.
async fn post_page_results(
    setup: &SweepTestAccount,
    request: &SignTransactionsRequest,
) -> Vec<TransactionResult> {
    completed_results(post_page(setup, request).await)
}

/// Checks that the result at `index` is `signed` for `psbt` and returns the
/// co-signed PSBT string. A legacy source's PSBT must be finalized.
fn assert_signed(
    setup: &SweepTestAccount,
    result: &TransactionResult,
    index: usize,
    psbt: &Psbt,
) -> String {
    assert_eq!(result.index, index);
    match &result.outcome {
        TransactionOutcome::Signed {
            txid,
            psbt: signed_psbt,
        } => {
            assert_eq!(txid, &psbt.unsigned_tx.compute_txid().to_string());
            let parsed: Psbt = signed_psbt.parse().expect("signed PSBT parses");
            assert_eq!(
                parsed.unsigned_tx.compute_txid(),
                psbt.unsigned_tx.compute_txid()
            );
            if setup.fixture.protocol == WalletTestProtocol::Legacy {
                check_finalized_psbt(
                    Some(SignTransactionResponse {
                        tx: signed_psbt.clone(),
                    }),
                    &setup.fixture.wallet,
                );
            }
            signed_psbt.clone()
        }
        other => panic!("index {index}: expected signed, got {other:?}"),
    }
}

fn assert_rejected(result: &TransactionResult, index: usize, code: RejectionCode) {
    assert_eq!(result.index, index);
    assert_eq!(
        result.outcome,
        TransactionOutcome::Rejected { error: code },
        "index {index}"
    );
}

fn assert_not_processed(result: &TransactionResult, index: usize) {
    assert_eq!(result.index, index);
    assert_eq!(
        result.outcome,
        TransactionOutcome::NotProcessed,
        "index {index}"
    );
}

/// A sweep PSBT that pays an address outside the destination wallet.
fn external_output_psbt(setup: &mut SweepTestAccount) -> Psbt {
    build_sweep_psbt_for_protocol(
        &mut setup.fixture,
        SweepDestination::External(gen_external_wallet_address().address),
    )
}

/// The same PSBT with every input claiming to spend from a foreign script.
fn foreign_input_psbt(mut psbt: Psbt) -> Psbt {
    let foreign_script = gen_external_wallet_address().address.script_pubkey();
    for input in &mut psbt.inputs {
        if let Some(utxo) = input.witness_utxo.as_mut() {
            utxo.script_pubkey = foreign_script.clone();
        }
    }
    psbt
}

/// The `position`-th distinct sweep to the setup's destination. A legacy
/// destination has a receive address per position. A private (CCD) one has a
/// single sweep address, so the fee rate (5, 6, 7... sat/vB) tells the
/// transactions apart.
async fn distinct_sweep_psbt(setup: &mut SweepTestAccount, position: u32) -> Psbt {
    match setup.fixture.protocol {
        WalletTestProtocol::Legacy => destination_sweep_psbt(setup, position).await,
        WalletTestProtocol::PrivateCcd => {
            destination_sweep_psbt_with_fee(setup, 0, 5 + u64::from(position)).await
        }
    }
}

// -----------------------------------------------------------------------------
// Page shape and keyset errors.
// -----------------------------------------------------------------------------

/// The active keyset is not a sweep source.
#[tokio::test]
async fn active_keyset_is_400() {
    let setup = setup_sweep_test_account(
        never_broadcasting_overrides(),
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;

    let response = setup
        .client
        .sign_transactions_with_keyset(
            &setup.fixture.account.id,
            &setup.destination_keyset_id,
            &page(&[MALFORMED_PSBT]),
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
        r#"{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"BAD_REQUEST","detail":"Invalid signing method for strategy"}]}"#
    );
}

#[tokio::test]
async fn unknown_keyset_is_404() {
    let setup = setup_sweep_test_account(
        never_broadcasting_overrides(),
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;
    let unknown_keyset_id = KeysetId::gen().expect("Failed to generate keyset id");

    let response = setup
        .client
        .sign_transactions_with_keyset(
            &setup.fixture.account.id,
            &unknown_keyset_id,
            &page(&[MALFORMED_PSBT]),
        )
        .await;

    assert_eq!(
        response.status_code,
        StatusCode::NOT_FOUND,
        "{}",
        response.body_string
    );
    assert_eq!(
        response.body_string,
        format!(
            r#"{{"errors":[{{"category":"INVALID_REQUEST_ERROR","code":"NOT_FOUND","detail":"Account doesn't have requested keyset: {unknown_keyset_id}"}}]}}"#
        )
    );
}

/// A keyset that belongs to another account is not found under this account's
/// path, with the same body as a keyset that does not exist.
#[tokio::test]
async fn keyset_of_another_account_is_404() {
    let overrides =
        never_broadcasting_overrides().feature_flags(pending_serial_flags(Some("true")));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router.clone()).await;
    let (account_id, own_keyset_id) = onboard_pending_account(&mut context, &client).await;
    let (_, other_keyset_id) = onboard_pending_account(&mut context, &client).await;
    assert_ne!(own_keyset_id, other_keyset_id);

    let response = client
        .sign_transactions_with_keyset(&account_id, &other_keyset_id, &page(&[MALFORMED_PSBT]))
        .await;

    assert_eq!(
        response.status_code,
        StatusCode::NOT_FOUND,
        "{}",
        response.body_string
    );
    assert_eq!(
        response.body_string,
        format!(
            r#"{{"errors":[{{"category":"INVALID_REQUEST_ERROR","code":"NOT_FOUND","detail":"Account doesn't have requested keyset: {other_keyset_id}"}}]}}"#
        )
    );
    assert_eq!(pending_verification_count(&bootstrap, &account_id).await, 0);
}

#[tokio::test]
async fn empty_page_is_400() {
    let setup = setup_sweep_test_account(
        never_broadcasting_overrides(),
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;

    let response = post_page(&setup, &page(&[])).await;

    assert_eq!(
        response.status_code,
        StatusCode::BAD_REQUEST,
        "{}",
        response.body_string
    );
    assert_eq!(
        response.body_string,
        r#"{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"BAD_REQUEST","detail":"A request needs at least one transaction"}]}"#
    );
}

// -----------------------------------------------------------------------------
// Pages that sign.
// -----------------------------------------------------------------------------

/// One page with every kind of outcome that needs no WSM failure: results come
/// back in request order with the right index, signed ones carry the right
/// txid and a valid PSBT, rejected ones carry their code, and a PSBT that is
/// sent twice is signed twice with the same bytes. The broadcaster is never
/// called.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn mixed_page(#[case] protocol: WalletTestProtocol) {
    let mut setup =
        setup_sweep_test_account(never_broadcasting_overrides(), protocol, protocol).await;

    let first = distinct_sweep_psbt(&mut setup, 0).await;
    let second = distinct_sweep_psbt(&mut setup, 1).await;
    assert_ne!(
        first.unsigned_tx.compute_txid(),
        second.unsigned_tx.compute_txid()
    );
    let external = external_output_psbt(&mut setup);

    let first_string = first.to_string();
    let second_string = second.to_string();
    let external_string = external.to_string();
    let results = post_page_results(
        &setup,
        &page(&[
            &first_string,
            MALFORMED_PSBT,
            &external_string,
            &second_string,
            "this is not base64 !!",
            &first_string,
        ]),
    )
    .await;

    assert_eq!(results.len(), 6);
    let signed_first = assert_signed(&setup, &results[0], 0, &first);
    assert_rejected(&results[1], 1, RejectionCode::InvalidPsbt);
    assert_rejected(&results[2], 2, RejectionCode::OutputsDontBelongToWallet);
    assert_signed(&setup, &results[3], 3, &second);
    assert_rejected(&results[4], 4, RejectionCode::InvalidPsbt);
    let signed_duplicate = assert_signed(&setup, &results[5], 5, &first);
    assert_eq!(signed_first, signed_duplicate);
}

/// The same page sent twice, with the original PSBTs, gets the same answer
/// both times, byte for byte.
#[tokio::test]
async fn retried_page() {
    let mut setup = setup_sweep_test_account(
        never_broadcasting_overrides(),
        WalletTestProtocol::PrivateCcd,
        WalletTestProtocol::PrivateCcd,
    )
    .await;
    let valid = distinct_sweep_psbt(&mut setup, 0).await;
    let other_valid = distinct_sweep_psbt(&mut setup, 1).await;
    assert_ne!(
        valid.unsigned_tx.compute_txid(),
        other_valid.unsigned_tx.compute_txid()
    );
    let external = external_output_psbt(&mut setup);
    let valid_string = valid.to_string();
    let other_valid_string = other_valid.to_string();
    let external_string = external.to_string();
    let request = page(&[
        &valid_string,
        MALFORMED_PSBT,
        &external_string,
        &other_valid_string,
    ]);

    let first_page = post_page_results(&setup, &request).await;
    let second_page = post_page_results(&setup, &request).await;

    assert_eq!(first_page.len(), 4);
    assert_signed(&setup, &first_page[0], 0, &valid);
    assert_rejected(&first_page[1], 1, RejectionCode::InvalidPsbt);
    assert_rejected(&first_page[2], 2, RejectionCode::OutputsDontBelongToWallet);
    assert_signed(&setup, &first_page[3], 3, &other_valid);
    assert_eq!(first_page, second_page);
}

/// For the same PSBT the server signature is the same bytes, within a page
/// and across pages. The PSBT is built once, so the app side is identical too.
#[rstest]
#[case::v1_legacy(WalletTestProtocol::Legacy)]
#[case::v2_private(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn signing_is_deterministic(#[case] protocol: WalletTestProtocol) {
    let mut setup =
        setup_sweep_test_account(never_broadcasting_overrides(), protocol, protocol).await;
    let psbt = destination_sweep_psbt(&mut setup, 0).await;
    let psbt_string = psbt.to_string();

    let first_page = post_page_results(&setup, &page(&[&psbt_string, &psbt_string])).await;
    let second_page = post_page_results(&setup, &page(&[&psbt_string])).await;

    assert_eq!(first_page.len(), 2);
    assert_eq!(second_page.len(), 1);
    let within_page_first = assert_signed(&setup, &first_page[0], 0, &psbt);
    let within_page_second = assert_signed(&setup, &first_page[1], 1, &psbt);
    let across_pages = assert_signed(&setup, &second_page[0], 0, &psbt);
    assert_eq!(within_page_first, within_page_second);
    assert_eq!(within_page_first, across_pages);
}

/// A page of more than the window size, through the real WSM. Every
/// transaction is different, so the order of the results is checked by txid.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy, 6)]
#[case::private(WalletTestProtocol::PrivateCcd, 8)]
#[tokio::test]
async fn large_page_through_wsm(#[case] protocol: WalletTestProtocol, #[case] size: u32) {
    let mut setup =
        setup_sweep_test_account(never_broadcasting_overrides(), protocol, protocol).await;
    let mut psbts = Vec::new();
    for position in 0..size {
        psbts.push(distinct_sweep_psbt(&mut setup, position).await);
    }
    let txids: HashSet<_> = psbts
        .iter()
        .map(|psbt| psbt.unsigned_tx.compute_txid())
        .collect();
    assert_eq!(txids.len(), size as usize, "the page's PSBTs are distinct");
    let strings: Vec<String> = psbts.iter().map(|psbt| psbt.to_string()).collect();

    let results = post_page_results(&setup, &SignTransactionsRequest { psbts: strings }).await;

    assert_eq!(results.len(), size as usize);
    for (index, (result, psbt)) in results.iter().zip(&psbts).enumerate() {
        assert_signed(&setup, result, index, psbt);
    }
}

/// Signing does not need Electrum, so a page signs when the server's Electrum
/// address refuses connections, and the broadcaster is never called. This only
/// shows that while the fixtures are on signet, the network whose Electrum
/// address `test_flags` makes unreachable.
#[tokio::test]
async fn page_signs_without_electrum() {
    let overrides = never_broadcasting_overrides().feature_flags(test_flags());
    let mut setup = setup_sweep_test_account(
        overrides,
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;
    let first = destination_sweep_psbt(&mut setup, 0).await;
    let second = destination_sweep_psbt(&mut setup, 1).await;

    let results =
        post_page_results(&setup, &page(&[&first.to_string(), &second.to_string()])).await;

    assert_eq!(results.len(), 2);
    assert_signed(&setup, &results[0], 0, &first);
    assert_signed(&setup, &results[1], 1, &second);
}

// -----------------------------------------------------------------------------
// Parity with the single-transaction endpoint.
// -----------------------------------------------------------------------------

/// A malformed PSBT, an external output and a foreign input are answered with
/// 400 by the single endpoint and with the matching code by the batch one.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn rejections_match_the_single_endpoint(#[case] protocol: WalletTestProtocol) {
    let mut setup =
        setup_sweep_test_account(never_broadcasting_overrides(), protocol, protocol).await;
    let valid = destination_sweep_psbt(&mut setup, 0).await;
    let cases = [
        (
            "malformed",
            MALFORMED_PSBT.to_string(),
            RejectionCode::InvalidPsbt,
        ),
        (
            "external output",
            external_output_psbt(&mut setup).to_string(),
            RejectionCode::OutputsDontBelongToWallet,
        ),
        (
            "foreign input",
            foreign_input_psbt(valid).to_string(),
            RejectionCode::InputsDontBelongToWallet,
        ),
    ];

    for (name, psbt, code) in cases {
        let single = setup
            .client
            .sign_transaction_with_keyset(
                &setup.fixture.account.id,
                &setup.source_keyset_id,
                &SignTransactionData {
                    psbt: psbt.clone(),
                    ..Default::default()
                },
            )
            .await;
        assert_eq!(
            single.status_code,
            StatusCode::BAD_REQUEST,
            "{name}: {}",
            single.body_string
        );

        let results =
            post_page_results(&setup, &SignTransactionsRequest { psbts: vec![psbt] }).await;
        assert_eq!(results.len(), 1, "{name}");
        assert_rejected(&results[0], 0, code);
    }
}

// -----------------------------------------------------------------------------
// Sanctions.
// -----------------------------------------------------------------------------

const BLOCKED_SIGNET_ADDRESS: &str = "tb1q763lyaz775cnd86mf7v59t4589fpejfrxwg0c2";

/// Overrides for an account that blocks an address.
fn sanctioned_overrides() -> GenServiceOverrides {
    let blocked = blocked_address();
    never_broadcasting_overrides().blocked_addresses(HashSet::from([blocked.to_string()]))
}

/// A signet address: the screener compares the address as the account's
/// network writes it.
fn blocked_address() -> Address {
    Address::from_str(BLOCKED_SIGNET_ADDRESS)
        .unwrap()
        .assume_checked()
}

/// A sweep PSBT that pays the blocked address. Sanctions win over the outputs
/// rule that the same PSBT also fails.
fn sanctioned_psbt(setup: &mut SweepTestAccount) -> Psbt {
    build_sweep_psbt_for_protocol(
        &mut setup.fixture,
        SweepDestination::External(blocked_address()),
    )
}

async fn screener_row_count(setup: &SweepTestAccount) -> usize {
    setup
        .bootstrap
        .services
        .screener_repository
        .test_fetch_for_account_id(&setup.fixture.account.id)
        .await
        .unwrap()
        .len()
}

/// The screener saves its hit with `block_in_place`, so these tests need the
/// multi-threaded runtime. Each test runs on its own account, so each leaves
/// exactly one row. They are separate tests because one test holding several
/// setups needs a larger stack than the test thread has in debug builds.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private(WalletTestProtocol::PrivateCcd)]
#[tokio::test(flavor = "multi_thread")]
async fn sanctioned_address_single_endpoint(#[case] protocol: WalletTestProtocol) {
    // The single endpoint answers 451.
    let mut setup = setup_sweep_test_account(sanctioned_overrides(), protocol, protocol).await;
    let psbt = sanctioned_psbt(&mut setup);
    let single = setup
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
        single.status_code,
        StatusCode::UNAVAILABLE_FOR_LEGAL_REASONS,
        "{}",
        single.body_string
    );
    assert_eq!(screener_row_count(&setup).await, 1);
}

#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private(WalletTestProtocol::PrivateCcd)]
#[tokio::test(flavor = "multi_thread")]
async fn sanctioned_address(#[case] protocol: WalletTestProtocol) {
    // The batch endpoint rejects it with the sanctions code.
    let mut setup = setup_sweep_test_account(sanctioned_overrides(), protocol, protocol).await;
    let psbt = sanctioned_psbt(&mut setup);
    let results = post_page_results(&setup, &page(&[&psbt.to_string()])).await;
    assert_eq!(results.len(), 1);
    assert_rejected(&results[0], 0, RejectionCode::SanctionedAddress);
    assert_eq!(screener_row_count(&setup).await, 1);
}

#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private(WalletTestProtocol::PrivateCcd)]
#[tokio::test(flavor = "multi_thread")]
async fn sanctioned_address_without_signatures(#[case] protocol: WalletTestProtocol) {
    // Without its signatures the PSBT still gets the sanctions code and the
    // same single row: the rules and the screener run before anything looks
    // at the signatures.
    let mut setup = setup_sweep_test_account(sanctioned_overrides(), protocol, protocol).await;
    let mut psbt = sanctioned_psbt(&mut setup);
    for input in &mut psbt.inputs {
        input.partial_sigs.clear();
    }
    let results = post_page_results(&setup, &page(&[&psbt.to_string()])).await;
    assert_eq!(results.len(), 1);
    assert_rejected(&results[0], 0, RejectionCode::SanctionedAddress);
    assert_eq!(screener_row_count(&setup).await, 1);
}

// -----------------------------------------------------------------------------
// Partial signatures that the enclave refuses.
// -----------------------------------------------------------------------------

#[derive(Clone, Copy, Debug)]
enum SignatureFault {
    /// Every input has no partial signature.
    Zero,
    /// Every input has the app signature and a second one from a foreign key.
    Two,
    /// Every input has a single signature, from a foreign key.
    ForeignKey,
}

/// Changes only `partial_sigs`, so the spend rules pass and the PSBT reaches
/// the enclave.
fn with_signature_fault(mut psbt: Psbt, fault: SignatureFault) -> Psbt {
    let secp = Secp256k1::new();
    let master_xprv = ExtendedPrivKey::new_master(BdkNetwork::Bitcoin, &[0; 32]).unwrap();
    let xpub = ExtendedPubKey::from_priv(&secp, &master_xprv);
    for input in &mut psbt.inputs {
        match fault {
            SignatureFault::Zero => input.partial_sigs.clear(),
            SignatureFault::Two | SignatureFault::ForeignKey => {
                if matches!(fault, SignatureFault::ForeignKey) {
                    input.partial_sigs.clear();
                }
                let signature = ecdsa::Signature::sighash_all(secp.sign_ecdsa(
                    &Message::from_digest_slice(&[0; 32]).unwrap(),
                    &master_xprv.private_key,
                ));
                input
                    .partial_sigs
                    .insert(PublicKey::new(xpub.to_pub().0), signature);
            }
        }
    }
    psbt
}

/// The enclave signs only a PSBT with exactly one partial signature on every
/// input, so zero or two signatures can never work: rejected. A signature from
/// a key outside the wallet is refused too, but the server cannot tell it from
/// a fault of its own: not processed. The single endpoint answers 500 to all
/// three.
#[rstest]
#[case::zero_legacy(WalletTestProtocol::Legacy, SignatureFault::Zero)]
#[case::zero_private(WalletTestProtocol::PrivateCcd, SignatureFault::Zero)]
#[case::two_legacy(WalletTestProtocol::Legacy, SignatureFault::Two)]
#[case::two_private(WalletTestProtocol::PrivateCcd, SignatureFault::Two)]
#[case::foreign_legacy(WalletTestProtocol::Legacy, SignatureFault::ForeignKey)]
#[case::foreign_private(WalletTestProtocol::PrivateCcd, SignatureFault::ForeignKey)]
#[tokio::test]
async fn partial_signature_faults(
    #[case] protocol: WalletTestProtocol,
    #[case] fault: SignatureFault,
) {
    let mut setup =
        setup_sweep_test_account(never_broadcasting_overrides(), protocol, protocol).await;
    let psbt = with_signature_fault(destination_sweep_psbt(&mut setup, 0).await, fault);
    let psbt_string = psbt.to_string();

    let results = post_page_results(&setup, &page(&[&psbt_string])).await;
    assert_eq!(results.len(), 1);
    match fault {
        SignatureFault::Zero | SignatureFault::Two => {
            assert_rejected(&results[0], 0, RejectionCode::InvalidPsbt)
        }
        SignatureFault::ForeignKey => assert_not_processed(&results[0], 0),
    }

    let single = setup
        .client
        .sign_transaction_with_keyset(
            &setup.fixture.account.id,
            &setup.source_keyset_id,
            &SignTransactionData {
                psbt: psbt_string,
                ..Default::default()
            },
        )
        .await;
    assert_eq!(
        single.status_code,
        StatusCode::INTERNAL_SERVER_ERROR,
        "{}",
        single.body_string
    );
    // The 500 must come from the enclave's refusal. A 500 alone would also be
    // the answer to any other fault on the way, a panic included.
    assert!(
        single
            .body_string
            .contains(r#""detail":"WSM error: Error Signing PSBT: Error from the enclave: "#),
        "{}",
        single.body_string
    );
    if matches!(fault, SignatureFault::Zero | SignatureFault::Two) {
        assert!(
            single
                .body_string
                .contains("Input does not only have one signature"),
            "{}",
            single.body_string
        );
    }
}

// -----------------------------------------------------------------------------
// Server signing switch.
// -----------------------------------------------------------------------------

const SIGN_TRANSACTIONS_ENABLED_FLAG: &str = "f8e-sign-transactions-enabled";

/// The flags of `feature_flags/overrides/test.toml`, with the signet Electrum
/// address unreachable. The override replaces the file, so every flag the
/// tests need is listed, the route's switch included.
fn test_flags() -> HashMap<String, String> {
    let mut flags = flags_with_unreachable_signet_electrum();
    flags.insert(
        SIGN_TRANSACTIONS_ENABLED_FLAG.to_string(),
        "true".to_string(),
    );
    flags
}

fn flags_with_server_signing_off() -> HashMap<String, String> {
    let mut flags = test_flags();
    flags.insert("f8e-mobile-pay-enabled".to_string(), "false".to_string());
    flags
}

/// With server signing off the page fails as a whole with 403.
#[tokio::test]
async fn server_signing_off_is_403() {
    let overrides = never_broadcasting_overrides().feature_flags(flags_with_server_signing_off());
    let setup = setup_sweep_test_account(
        overrides,
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;

    let response = post_page(&setup, &page(&[MALFORMED_PSBT])).await;

    assert_eq!(
        response.status_code,
        StatusCode::FORBIDDEN,
        "{}",
        response.body_string
    );
    // Not the route's own switch, which has a different detail.
    assert!(
        response
            .body_string
            .contains("Server side signing is disabled"),
        "{}",
        response.body_string
    );
}

/// Server signing is checked before the keyset, so with it off an unknown
/// keyset still gets 403.
#[tokio::test]
async fn server_signing_off_with_unknown_keyset_is_403() {
    let overrides = never_broadcasting_overrides().feature_flags(flags_with_server_signing_off());
    let setup = setup_sweep_test_account(
        overrides,
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;
    let unknown_keyset_id = KeysetId::gen().expect("Failed to generate keyset id");

    let response = setup
        .client
        .sign_transactions_with_keyset(
            &setup.fixture.account.id,
            &unknown_keyset_id,
            &page(&[MALFORMED_PSBT]),
        )
        .await;

    assert_eq!(
        response.status_code,
        StatusCode::FORBIDDEN,
        "{}",
        response.body_string
    );
    assert!(
        response
            .body_string
            .contains("Server side signing is disabled"),
        "{}",
        response.body_string
    );
}

// -----------------------------------------------------------------------------
// Pending hardware serial verification.
// -----------------------------------------------------------------------------

const HARDWARE_VERIFICATION_ENABLED_FLAG: &str = "f8e-hardware-verification-enabled";
const HARDWARE_VERIFICATION_REQUIRED_FLAG: &str = "f8e-hardware-verification-required";

/// Server signing and hardware verification on, and the route's switch set to
/// `switch`. `None` leaves the switch out of the map.
fn pending_serial_flags(switch: Option<&str>) -> HashMap<String, String> {
    let mut flags = HashMap::from([
        (
            HARDWARE_VERIFICATION_ENABLED_FLAG.to_string(),
            "true".to_string(),
        ),
        (
            HARDWARE_VERIFICATION_REQUIRED_FLAG.to_string(),
            "true".to_string(),
        ),
        ("f8e-mobile-pay-enabled".to_string(), "true".to_string()),
    ]);
    if let Some(switch) = switch {
        flags.insert(
            SIGN_TRANSACTIONS_ENABLED_FLAG.to_string(),
            switch.to_string(),
        );
    }
    flags
}

fn experimentation_headers() -> HeaderMap {
    let mut headers = HeaderMap::new();
    headers.insert(
        "Bitkey-App-Installation-Id",
        HeaderValue::from_static("test-app-installation-id"),
    );
    headers
}

fn magic_attestation() -> HardwareAttestation {
    HardwareAttestation {
        signature: b"good".to_vec(),
        cert_chain: vec![b"good".to_vec()],
    }
}

/// An enrolled account whose active keyset is `Pending`, and a second
/// (inactive) keyset to sweep from.
async fn onboard_pending_account(
    context: &mut TestContext,
    client: &TestClient,
) -> (AccountId, KeysetId) {
    let keys = create_new_authkeys(context);
    let request = CreateAccountRequestV2 {
        auth: FullAccountAuthKeysInputV2 {
            app_pub: keys.app.public_key,
            hardware_pub: keys.hw.public_key,
            recovery_pub: keys.recovery.public_key,
            hardware_type: HardwareType::default(),
        },
        spend: SpendingKeysetInputV2 {
            network: bdk_utils::bdk::bitcoin::Network::Signet,
            app_pub: create_pubkey(),
            hardware_pub: create_pubkey(),
            hardware_attestation: Some(magic_attestation()),
        },
        is_test_account: true,
    };
    let response = client
        .create_account_v2_with_headers(context, experimentation_headers(), &request)
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );
    let account_id = response.body.unwrap().account_id;

    let request = SpendingKeysetInputV2 {
        network: bdk_utils::bdk::bitcoin::Network::Signet,
        app_pub: create_pubkey(),
        hardware_pub: create_pubkey(),
        hardware_attestation: Some(magic_attestation()),
    };
    let response = client
        .create_keyset_v2_with_headers(&account_id.to_string(), experimentation_headers(), &request)
        .await;
    assert_eq!(
        response.status_code,
        StatusCode::OK,
        "{}",
        response.body_string
    );
    (account_id, response.body.unwrap().keyset_id)
}

async fn pending_verification_count(bootstrap: &Bootstrap, account_id: &AccountId) -> usize {
    bootstrap
        .services
        .privileged_action_service
        .privileged_action_repository
        .fetch_for_account_id::<()>(
            account_id,
            Some(AuthorizationStrategyDiscriminants::OutOfBand),
            Some(PrivilegedActionType::VerifyHardwareSerial),
            Some(types::privileged_action::repository::RecordStatus::Pending),
        )
        .await
        .expect("fetch instances")
        .len()
}

/// When the destination keyset still waits for its hardware serial check, a
/// page signs nothing and starts one verification, and a second page does not
/// start another.
#[tokio::test]
async fn pending_hardware_serial_signs_nothing() {
    let overrides =
        never_broadcasting_overrides().feature_flags(pending_serial_flags(Some("true")));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router.clone()).await;
    let (account_id, source_keyset_id) = onboard_pending_account(&mut context, &client).await;

    for _ in 0..2 {
        let response = client
            .sign_transactions_with_keyset(
                &account_id,
                &source_keyset_id,
                &page(&[MALFORMED_PSBT, MALFORMED_PSBT]),
            )
            .await;
        assert_eq!(
            response.status_code,
            StatusCode::OK,
            "{}",
            response.body_string
        );
        match response.body.expect("response body") {
            PrivilegedActionResponse::Pending(_) => {}
            PrivilegedActionResponse::Completed(completed) => {
                panic!("expected Pending, got results: {:?}", completed.results)
            }
        }
        assert!(
            response.body_string.contains("privileged_action_instance"),
            "{}",
            response.body_string
        );
        assert!(
            !response.body_string.contains("results"),
            "{}",
            response.body_string
        );
        assert_eq!(pending_verification_count(&bootstrap, &account_id).await, 1);
    }
}

// -----------------------------------------------------------------------------
// The page cap and the route's switch.
// -----------------------------------------------------------------------------

/// Posts a page of `size` malformed PSBTs for an account whose sweep would
/// start a hardware verification if the request got as far as preparing it,
/// and returns the response with the number of verifications that were
/// started.
async fn post_to_pending_account(
    switch: Option<&str>,
    size: usize,
) -> (
    Response<PrivilegedActionResponse<SignTransactionsResponse>>,
    usize,
) {
    let overrides = never_broadcasting_overrides().feature_flags(pending_serial_flags(switch));
    let (mut context, bootstrap) = gen_services_with_overrides(overrides).await;
    let client = TestClient::new(bootstrap.router.clone()).await;
    let (account_id, source_keyset_id) = onboard_pending_account(&mut context, &client).await;

    let response = client
        .sign_transactions_with_keyset(
            &account_id,
            &source_keyset_id,
            &SignTransactionsRequest {
                psbts: vec![MALFORMED_PSBT.to_string(); size],
            },
        )
        .await;
    let verifications = pending_verification_count(&bootstrap, &account_id).await;
    (response, verifications)
}

/// One more than the cap is 413 with the cap in the body, and the sweep is
/// never prepared: no hardware verification starts.
#[tokio::test]
async fn page_over_the_cap_is_413() {
    let (response, verifications) = post_to_pending_account(Some("true"), 51).await;

    assert_eq!(
        response.status_code,
        StatusCode::PAYLOAD_TOO_LARGE,
        "{}",
        response.body_string
    );
    assert_eq!(
        response.body_string,
        r#"{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"REQUEST_ENTITY_TOO_LARGE","detail":"A request holds at most 50 transactions"}],"max_transactions":50}"#
    );
    assert_eq!(verifications, 0, "prepare_sweep must not be reached");
}

/// The cap itself is accepted: a page of 50 gets 50 results. The PSBTs are all
/// malformed, so this shows the boundary and the shape of the answer, not that
/// a full page of real PSBTs completes or how long it takes.
#[tokio::test]
async fn page_at_the_cap_is_accepted() {
    let setup = setup_sweep_test_account(
        never_broadcasting_overrides().feature_flags(test_flags()),
        WalletTestProtocol::Legacy,
        WalletTestProtocol::Legacy,
    )
    .await;

    let results = post_page_results(
        &setup,
        &SignTransactionsRequest {
            psbts: vec![MALFORMED_PSBT.to_string(); 50],
        },
    )
    .await;

    assert_eq!(results.len(), 50);
    for (index, result) in results.iter().enumerate() {
        assert_rejected(result, index, RejectionCode::InvalidPsbt);
    }
}

/// A switch that is off, missing or of the wrong type gives 403 and the sweep
/// is never prepared, whatever the size of the page. The switch is checked
/// before the cap. The same account with the switch on starts a verification
/// (see `pending_hardware_serial_signs_nothing`), so a count of zero shows
/// that the request stopped early.
#[rstest]
#[case::off(Some("false"))]
#[case::missing(None)]
#[case::wrong_type(Some("yes please"))]
#[tokio::test]
async fn switch_not_on_is_403(#[case] switch: Option<&str>) {
    for size in [1, 51] {
        let (response, verifications) = post_to_pending_account(switch, size).await;

        assert_eq!(
            response.status_code,
            StatusCode::FORBIDDEN,
            "page of {size}: {}",
            response.body_string
        );
        assert_eq!(
            response.body_string,
            r#"{"errors":[{"category":"AUTHENTICATION_ERROR","code":"FORBIDDEN","detail":"Signing transactions is currently disabled"}]}"#
        );
        assert_eq!(
            verifications, 0,
            "page of {size}: prepare_sweep must not be reached"
        );
    }
}

// -----------------------------------------------------------------------------
// The fee limit on a signed sweep.
// -----------------------------------------------------------------------------

/// A PSBT whose signed transaction pays more than 25,000 sat/vB is rejected
/// as `INVALID_PSBT`, and the slot carries no PSBT and no txid. The ordinary
/// PSBT on the same page is signed. The broadcaster is never called.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn fee_rate_above_the_limit_is_rejected(#[case] protocol: WalletTestProtocol) {
    let mut setup =
        setup_sweep_test_account(never_broadcasting_overrides(), protocol, protocol).await;
    let high_fee =
        destination_sweep_psbt_overstating_inputs(&mut setup, 0, OVERSTATED_INPUT_SATS).await;
    let ordinary = destination_sweep_psbt(&mut setup, 0).await;
    assert_ne!(
        high_fee.unsigned_tx.compute_txid(),
        ordinary.unsigned_tx.compute_txid()
    );

    let response = post_page(
        &setup,
        &page(&[&high_fee.to_string(), &ordinary.to_string()]),
    )
    .await;
    let body = response.body_string.clone();
    let results = completed_results(response);

    assert_eq!(results.len(), 2);
    assert_rejected(&results[0], 0, RejectionCode::InvalidPsbt);
    assert_signed(&setup, &results[1], 1, &ordinary);

    // The rejected slot is only its index, status and code.
    let json: serde_json::Value = serde_json::from_str(&body).expect("response is JSON");
    assert_eq!(
        json["results"][0],
        serde_json::json!({"index": 0, "status": "rejected", "error": "INVALID_PSBT"})
    );
    // Nothing of the refused transaction is in the body.
    assert!(!body.contains(&high_fee.unsigned_tx.compute_txid().to_string()));
    assert!(!body.contains(&high_fee.to_string()));
}

// -----------------------------------------------------------------------------
// The active keyset is checked again before a page is returned.
// -----------------------------------------------------------------------------

/// The account rotates its active keyset after the sweep was prepared, so the
/// prepared sweep still pays the old one. A request cannot be paused inside
/// the route, so the test calls `sign_page`, the function the route calls to
/// sign a page and then check once. If the check were removed from it, this
/// test would fail.
///
/// Before the rotation the page is signed. After it, the page gets the 409 of
/// the single endpoint, and nothing of any result is in the body. A page that
/// signed nothing gets the same 409, because its rejections were decided
/// against the old destination.
#[rstest]
#[case::legacy(WalletTestProtocol::Legacy)]
#[case::private(WalletTestProtocol::PrivateCcd)]
#[tokio::test]
async fn page_is_refused_when_the_active_keyset_changed_while_signing(
    #[case] protocol: WalletTestProtocol,
) {
    let mut setup =
        setup_sweep_test_account(never_broadcasting_overrides(), protocol, protocol).await;
    let psbt = destination_sweep_psbt(&mut setup, 0).await;
    let psbts = vec![MALFORMED_PSBT.to_string(), psbt.to_string()];
    let account_service = &setup.bootstrap.services.account_service;
    let account_id = &setup.fixture.account.id;

    let prepared = prepare_ready_sweep(&setup).await;

    // Nothing has changed yet: the page is signed.
    let results = sign_page(account_service, account_id, &prepared, psbts.clone())
        .await
        .expect("the destination is still active");
    assert_rejected(&results[0], 0, RejectionCode::InvalidPsbt);
    let signed_psbt = assert_signed(&setup, &results[1], 1, &psbt);

    // The account rotates after prepare.
    let new_active_keyset_id = create_and_activate_keyset(&setup, protocol).await;
    assert_ne!(new_active_keyset_id, setup.destination_keyset_id);

    let error = sign_page(account_service, account_id, &prepared, psbts)
        .await
        .expect_err("the destination is no longer active");
    assert!(
        matches!(error, SignTransactionsError::ActiveKeysetChanged),
        "{error:?}"
    );

    // What the route answers instead of the page: the single endpoint's 409.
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
    assert!(!body.contains(&signed_psbt));
    assert!(!body.contains(&psbt.unsigned_tx.compute_txid().to_string()));
    for key in ["results", "psbt", "txid", "status"] {
        assert!(!body.contains(key), "the body must not hold `{key}`");
    }

    // A page that signed nothing is refused too: its rejections were decided
    // against the old destination.
    let error = sign_page(
        account_service,
        account_id,
        &prepared,
        vec![MALFORMED_PSBT.to_string()],
    )
    .await
    .expect_err("the destination is no longer active");
    assert!(
        matches!(error, SignTransactionsError::ActiveKeysetChanged),
        "{error:?}"
    );
}

/// If the account cannot be read for the check, the page fails closed: it
/// returns the account error and no result, so no signature is released.
#[tokio::test]
async fn page_check_fails_closed_when_the_account_read_fails() {
    let mut setup = setup_sweep_test_account(
        never_broadcasting_overrides(),
        WalletTestProtocol::PrivateCcd,
        WalletTestProtocol::PrivateCcd,
    )
    .await;
    let psbt = destination_sweep_psbt(&mut setup, 0).await;
    let prepared = prepare_ready_sweep(&setup).await;
    let unknown_account_id = AccountId::gen().unwrap();

    let error = sign_page(
        &setup.bootstrap.services.account_service,
        &unknown_account_id,
        &prepared,
        vec![psbt.to_string()],
    )
    .await
    .expect_err("a page whose account cannot be read must not be released");

    assert!(
        matches!(error, SignTransactionsError::Api(_)),
        "expected the account error, got {error:?}"
    );
    let response = error.into_response();
    assert_eq!(
        response.status(),
        StatusCode::NOT_FOUND,
        "the account error is returned unchanged"
    );
    let body = axum::body::to_bytes(response.into_body(), usize::MAX)
        .await
        .unwrap();
    let body = String::from_utf8(body.to_vec()).unwrap();
    assert!(!body.contains(&psbt.unsigned_tx.compute_txid().to_string()));
    assert!(!body.contains("psbt"));
}
