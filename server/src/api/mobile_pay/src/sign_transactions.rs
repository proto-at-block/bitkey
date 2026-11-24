//! The batch sign-transactions endpoint: wire types, the classification of a
//! signing failure into a per-transaction result, the windowed runner and the
//! per-transaction pipeline.
//!
//! The route and handler live in [`crate::routes`]; the parts that do not need
//! the web framework live here so they can be tested on their own.

use std::future::Future;
use std::str::FromStr;

use axum::{
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};
use bdk_utils::bdk::bitcoin::psbt::Psbt;
use errors::ApiError;
use feature_flags::{
    flag::{evaluate_flag_value, Flag},
    service::Service as FeatureFlagsService,
};
use futures::stream::{self, StreamExt};
use instrumentation::{metrics::KeyValue, middleware::CLIENT_REQUEST_CONTEXT};
use serde::{Deserialize, Serialize};
use thiserror::Error;
use tracing::{error, warn};
use transaction_verification::gating::account_context_key;
use types::account::identifiers::AccountId;
use utoipa::ToSchema;

use account::service::Service as AccountService;

use crate::error::SigningError;
use crate::metrics::{APP_ID_KEY, CODE_KEY, SIGN_TRANSACTIONS_RESULT, STATUS_KEY};
use crate::routes::{ensure_destination_still_active, SignTransactionError};
use crate::signing_strategies::PreparedSweep;
use crate::spend_rules::errors::SpendRuleCheckError;

/// Kill switch for the batch route. Read fail-closed: off, missing or of the
/// wrong type all mean the route answers 403.
pub(crate) const SIGN_TRANSACTIONS_ENABLED: Flag<bool> = Flag::new("f8e-sign-transactions-enabled");

/// The most transactions one page may hold.
// TODO(BKW-2667): set the final page size and add the request body limit.
pub const MAX_PSBTS_PER_PAGE: usize = 50;

/// How many transactions are signed at the same time within one page.
pub(crate) const SIGN_WINDOW: usize = 3;

/// Request body of the batch route. Each PSBT is a string so that one bad
/// entry fails only its own slot, not the whole body.
#[derive(Clone, Debug, Default, Serialize, Deserialize, ToSchema)]
pub struct SignTransactionsRequest {
    /// Base64 PSBTs, each signed by the app. At most [`MAX_PSBTS_PER_PAGE`].
    pub psbts: Vec<String>,
}

/// Response body of the batch route: one result per request PSBT, in request
/// order.
///
/// If the account's active keyset changed while the page was signed, the route
/// answers 409 `ACTIVE_KEYSET_CHANGED` instead, with no result and no
/// signature: the app prepares the sweep again.
#[derive(Clone, Debug, Serialize, Deserialize, ToSchema, PartialEq, Eq)]
pub struct SignTransactionsResponse {
    pub results: Vec<TransactionResult>,
}

/// The result for one PSBT of the request.
#[derive(Clone, Debug, Serialize, Deserialize, ToSchema, PartialEq, Eq)]
pub struct TransactionResult {
    /// The position of the PSBT in the request.
    pub index: usize,
    #[serde(flatten)]
    pub outcome: TransactionOutcome,
}

/// What happened to one PSBT.
#[derive(Clone, Debug, Serialize, Deserialize, ToSchema, PartialEq, Eq)]
#[serde(tag = "status", rename_all = "snake_case")]
pub enum TransactionOutcome {
    /// Co-signed by the server.
    ///
    /// This does not mean the network will accept the transaction. The server
    /// checks the sweep rules and that the signed PSBT extracts to a
    /// transaction (a fee rate at most 25,000 sat/vB), but it does not check
    /// the signatures or the inputs against the chain: the fee may be below
    /// the relay minimum, the locktime may be in the future, or the inputs may
    /// be spent already.
    ///
    /// A `signed` result whose broadcast fails is final for that PSBT. The
    /// app must not send the co-signed PSBT again, and sending the original
    /// again returns the same signature. It must build a new PSBT from the
    /// current UTXOs. `bad-txns-inputs-missingorspent` usually means that an
    /// earlier broadcast of the same inputs already went through.
    Signed {
        /// The transaction id.
        txid: String,
        /// The co-signed PSBT, base64.
        psbt: String,
    },
    /// Will never be signed. Do not send it again.
    Rejected {
        /// Why it was rejected.
        error: RejectionCode,
    },
    /// Not signed, and safe to send again.
    NotProcessed,
}

impl TransactionResult {
    pub fn signed(index: usize, txid: String, psbt: String) -> Self {
        Self {
            index,
            outcome: TransactionOutcome::Signed { txid, psbt },
        }
    }

    pub fn rejected(index: usize, error: RejectionCode) -> Self {
        Self {
            index,
            outcome: TransactionOutcome::Rejected { error },
        }
    }

    pub fn not_processed(index: usize) -> Self {
        Self {
            index,
            outcome: TransactionOutcome::NotProcessed,
        }
    }
}

/// Why a transaction was rejected. The detail stays in the server logs.
#[derive(Clone, Copy, Debug, Serialize, Deserialize, ToSchema, PartialEq, Eq)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RejectionCode {
    /// The PSBT cannot be parsed, or can never be signed as sent.
    InvalidPsbt,
    /// An output does not pay the destination wallet.
    OutputsDontBelongToWallet,
    /// An input does not belong to the source wallet.
    InputsDontBelongToWallet,
    /// A script pubkey in the PSBT cannot be checked.
    InvalidScriptPubkeys,
    /// An input or output belongs to a sanctioned party.
    SanctionedAddress,
    /// The PSBT is not fully signed after the server signature.
    PsbtNotFullySigned,
}

impl RejectionCode {
    /// The code as it appears on the wire, for metric tags.
    fn as_str(self) -> &'static str {
        match self {
            RejectionCode::InvalidPsbt => "INVALID_PSBT",
            RejectionCode::OutputsDontBelongToWallet => "OUTPUTS_DONT_BELONG_TO_WALLET",
            RejectionCode::InputsDontBelongToWallet => "INPUTS_DONT_BELONG_TO_WALLET",
            RejectionCode::InvalidScriptPubkeys => "INVALID_SCRIPT_PUBKEYS",
            RejectionCode::SanctionedAddress => "SANCTIONED_ADDRESS",
            RejectionCode::PsbtNotFullySigned => "PSBT_NOT_FULLY_SIGNED",
        }
    }

    /// Lower wins when a transaction fails several rules: sanctions first,
    /// then the codes in the order they are listed here.
    fn priority(self) -> u8 {
        match self {
            RejectionCode::SanctionedAddress => 0,
            RejectionCode::InvalidPsbt => 1,
            RejectionCode::OutputsDontBelongToWallet => 2,
            RejectionCode::InputsDontBelongToWallet => 3,
            RejectionCode::InvalidScriptPubkeys => 4,
            RejectionCode::PsbtNotFullySigned => 5,
        }
    }
}

/// How a signing failure is reported.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Classification {
    /// The same PSBT always gets the same answer.
    Rejected(RejectionCode),
    /// Nothing was signed, and sending it again can work.
    Retriable,
}

/// Classifies the failure of [`PreparedSweep::sign_one`].
///
/// `one_signature_per_input` is whether the request PSBT had exactly one
/// partial signature on every input. It is only read after a WSM failure.
///
/// Every `match` here is exhaustive with no wildcard arm, so a new error
/// variant stops the build until it is classified.
pub(crate) fn classify(error: &SigningError, one_signature_per_input: bool) -> Classification {
    match error {
        SigningError::SpendRuleCheckFailed(errors) => classify_rule_failures(&errors.0),
        SigningError::PsbtSigning(wsm_error) => {
            classify_wsm_error(wsm_error, one_signature_per_input)
        }
        // The signed PSBT could not be finalized or is incomplete. These
        // depend only on the PSBT.
        SigningError::InvalidPsbt(_) | SigningError::InvalidKeysetType(_) => {
            Classification::Rejected(RejectionCode::InvalidPsbt)
        }
        SigningError::CannotBroadcastNonFullySignedPsbt => {
            Classification::Rejected(RejectionCode::PsbtNotFullySigned)
        }
        // The server signed it, but the signed transaction does not extract
        // (its fee rate is above the limit, or an input value is missing or
        // too small). The signature is discarded. It depends only on the
        // PSBT, so sending it again gives the same answer.
        SigningError::SweepNotExtractable => Classification::Rejected(RejectionCode::InvalidPsbt),
        // Mobile Pay checks. A sweep never raises them; this is the closest
        // code if one ever does.
        SigningError::TransactionVerificationRequired
        | SigningError::TransactionVerification(_) => {
            Classification::Rejected(RejectionCode::InvalidPsbt)
        }
        // WSM's reply did not parse. That is a WSM fault, not a bad request
        // PSBT, which was already parsed.
        SigningError::PsbtParsingFailed(_) => Classification::Retriable,
        // The server's own state or dependencies. Nothing was signed.
        SigningError::ServerSigningDisabled
        | SigningError::MobilePayDisabled
        | SigningError::BdkUtils(_)
        | SigningError::NoSpendKeyset(_)
        | SigningError::NoActiveSpendKeyset
        | SigningError::MissingMobilePaySettings
        | SigningError::CouldNotGetSpendingRecords(_)
        | SigningError::ExchangeRate(_)
        | SigningError::DatabaseError(_)
        | SigningError::MobilePayDatetimeError(_)
        | SigningError::ConflictingKeysetType
        | SigningError::InvalidSigningMethodForStrategy
        // `sign_one` never returns this: only the strategy factory does, for
        // a caller that asks it to build a sweep. If it ever came back here,
        // the server is wired wrong, not the PSBT, and nothing was signed.
        | SigningError::SweepRequiresPrepareSweep => Classification::Retriable,
    }
}

/// Every WSM failure is retriable: the server cannot tell a PSBT that WSM will
/// never sign from an outage. The exception is a PSBT without exactly one
/// partial signature on every input, which WSM refuses before it signs, so it
/// can never be signed.
fn classify_wsm_error(
    error: &wsm_rust_client::Error,
    one_signature_per_input: bool,
) -> Classification {
    let classification = match error {
        wsm_rust_client::Error::URLParse(_)
        | wsm_rust_client::Error::Request(_)
        | wsm_rust_client::Error::RequestMiddleware(_)
        | wsm_rust_client::Error::Wsm(_)
        | wsm_rust_client::Error::NotImplemented(_)
        | wsm_rust_client::Error::SerdeJson(_) => Classification::Retriable,
    };
    if one_signature_per_input {
        classification
    } else {
        Classification::Rejected(RejectionCode::InvalidPsbt)
    }
}

/// The code for one failed rule, or `None` when the rule did not reach a
/// verdict about the transaction.
fn rule_rejection_code(error: &SpendRuleCheckError) -> Option<RejectionCode> {
    match error {
        SpendRuleCheckError::InputsOutputsBelongToSanctionedIndividuals => {
            Some(RejectionCode::SanctionedAddress)
        }
        SpendRuleCheckError::OutputsDontBelongToDestinationWallet => {
            Some(RejectionCode::OutputsDontBelongToWallet)
        }
        SpendRuleCheckError::PsbtInputsDontBelongToOriginWallet => {
            Some(RejectionCode::InputsDontBelongToWallet)
        }
        SpendRuleCheckError::InvalidScriptPubKeys => Some(RejectionCode::InvalidScriptPubkeys),
        SpendRuleCheckError::BdkUtils(_)
        | SpendRuleCheckError::InvalidChaincodeDelegationPsbt(_) => {
            Some(RejectionCode::InvalidPsbt)
        }
        // The screener itself failed. That is a service fault, not a verdict.
        SpendRuleCheckError::ScreenerError => None,
        // The sweep rule sets never raise the rules below: they belong to
        // Mobile Pay spends and sweeps out of the origin wallet. If one ever
        // appears, the closest code is used so the transaction is still
        // refused.
        SpendRuleCheckError::PsbtOutputsBelongToOriginWallet => {
            Some(RejectionCode::OutputsDontBelongToWallet)
        }
        SpendRuleCheckError::SpendLimitExceeded(..)
        | SpendRuleCheckError::RecordedSpendMismatch
        | SpendRuleCheckError::ChangeLimitExceeded
        | SpendRuleCheckError::ChangeCommitmentRequired
        | SpendRuleCheckError::ChangeProofInvalid { .. }
        | SpendRuleCheckError::ChangeIndexLimitExceeded { .. }
        | SpendRuleCheckError::SpendLimitInactive
        | SpendRuleCheckError::CouldNotFetchSpendAmount(_)
        | SpendRuleCheckError::TransactionVerificationRequired
        | SpendRuleCheckError::InvalidCommitment
        | SpendRuleCheckError::InvalidTransactionVerificationGrant
        | SpendRuleCheckError::GenerateTransactionVerificationMessage
        | SpendRuleCheckError::CalculateChainedSighashes
        | SpendRuleCheckError::VerifyTransactionVerificationMessage(_) => {
            Some(RejectionCode::InvalidPsbt)
        }
    }
}

/// Picks the result for a list of rule failures. Every rule runs, so a
/// transaction can fail several at once. Sanctions win, then the order of
/// [`RejectionCode`]. A list that holds only screener failures is retriable.
fn classify_rule_failures(errors: &[SpendRuleCheckError]) -> Classification {
    errors
        .iter()
        .filter_map(rule_rejection_code)
        .min_by_key(|code| code.priority())
        .map_or(Classification::Retriable, Classification::Rejected)
}

/// Whether every input has exactly one partial signature. WSM refuses any
/// other PSBT before it signs.
fn has_one_signature_per_input(psbt: &Psbt) -> bool {
    psbt.inputs
        .iter()
        .all(|input| input.partial_sigs.len() == 1)
}

/// Turns the outcome of signing one PSBT into its result and logs the cause of
/// anything that was not signed.
fn result_for(
    index: usize,
    outcome: Result<(String, String), SigningError>,
    one_signature_per_input: bool,
) -> TransactionResult {
    match outcome {
        Ok((txid, psbt)) => TransactionResult::signed(index, txid, psbt),
        Err(signing_error) => match classify(&signing_error, one_signature_per_input) {
            Classification::Rejected(code) => {
                warn!(index, ?code, "Transaction rejected: {signing_error}");
                TransactionResult::rejected(index, code)
            }
            Classification::Retriable => {
                error!(index, "Transaction not processed: {signing_error}");
                TransactionResult::not_processed(index)
            }
        },
    }
}

/// The `status` and `code` tags of a result's metric. Only a rejected result
/// has a code.
fn result_tags(outcome: &TransactionOutcome) -> (&'static str, Option<&'static str>) {
    match outcome {
        TransactionOutcome::Signed { .. } => ("signed", None),
        TransactionOutcome::Rejected { error } => ("rejected", Some(error.as_str())),
        TransactionOutcome::NotProcessed => ("not_processed", None),
    }
}

/// Counts one result in `sign_transactions_result`.
fn record_result(result: &TransactionResult) {
    let (status, code) = result_tags(&result.outcome);
    let mut attributes = vec![KeyValue::new(STATUS_KEY, status)];
    if let Some(code) = code {
        attributes.push(KeyValue::new(CODE_KEY, code));
    }
    if let Ok(Some(app_id)) = CLIENT_REQUEST_CONTEXT.try_with(|c| c.app_id.clone()) {
        attributes.push(KeyValue::new(APP_ID_KEY, app_id));
    }
    SIGN_TRANSACTIONS_RESULT.add(1, &attributes);
}

/// Everything that happens to one PSBT of a page, in one place: parse, check
/// the rules and sign. Any further per-PSBT check belongs here. An error here
/// never stops the other PSBTs of the page.
async fn process_one(prepared: &PreparedSweep, index: usize, psbt: String) -> TransactionResult {
    let psbt = match Psbt::from_str(&psbt) {
        Ok(psbt) => psbt,
        Err(parse_error) => {
            warn!(
                index,
                "Transaction rejected: could not parse the PSBT: {parse_error}"
            );
            return TransactionResult::rejected(index, RejectionCode::InvalidPsbt);
        }
    };
    // Read before `sign_one` takes the PSBT, and only used after a WSM error.
    let one_signature_per_input = has_one_signature_per_input(&psbt);

    let outcome = match prepared.sign_one(psbt).await {
        Ok(signed) => {
            let psbt = signed.psbt();
            Ok((
                psbt.unsigned_tx.compute_txid().to_string(),
                psbt.to_string(),
            ))
        }
        Err(signing_error) => Err(signing_error),
    };
    result_for(index, outcome, one_signature_per_input)
}

/// Runs `f` for every item with at most `window` calls in flight, on the
/// caller's task, and returns the results in the order of `items`. An item
/// that fails does not stop the others: `f` decides what a failure looks like.
async fn run_windowed<I, R, F, Fut>(items: I, window: usize, f: F) -> Vec<R>
where
    I: IntoIterator,
    F: FnMut(I::Item) -> Fut,
    Fut: Future<Output = R>,
{
    stream::iter(items).map(f).buffered(window).collect().await
}

/// Signs a page and releases it only if the destination is still active.
///
/// Every PSBT goes through [`process_one`] (which calls
/// [`PreparedSweep::sign_one`]), at most [`SIGN_WINDOW`] at a time. Then, once
/// for the whole page, [`ensure_destination_still_active`] re-reads the
/// account. If the account rotated its active keyset since the sweep was
/// prepared, or the account cannot be read, the error is returned and every
/// result of the page, signatures included, is dropped.
///
/// The check runs for every page, signed or not: a rejection such as
/// `OUTPUTS_DONT_BELONG_TO_WALLET` was decided against the prepared
/// destination, so it is only true while that keyset is still active.
///
/// The handler and the tests both call this function, so a signature cannot
/// leave a page without the check.
pub async fn sign_page(
    account_service: &AccountService,
    account_id: &AccountId,
    prepared: &PreparedSweep,
    psbts: Vec<String>,
) -> Result<Vec<TransactionResult>, SignTransactionsError> {
    let results = run_windowed(
        psbts.into_iter().enumerate(),
        SIGN_WINDOW,
        |(index, psbt)| process_one(prepared, index, psbt),
    )
    .await;
    results.iter().for_each(record_result);

    // Once for the whole page, whatever its results: a `rejected` result
    // can depend on the destination too (OUTPUTS_DONT_BELONG_TO_WALLET is
    // checked against the keyset that was active when the sweep was
    // prepared).
    ensure_destination_still_active(account_service, account_id, prepared).await?;
    Ok(results)
}

/// Whether the batch route is switched on for the account. Off, missing or of
/// the wrong type all mean off.
pub(crate) fn sign_transactions_enabled(
    feature_flags_service: &FeatureFlagsService,
    account_id: &AccountId,
) -> bool {
    evaluate_flag_value::<bool>(
        feature_flags_service,
        SIGN_TRANSACTIONS_ENABLED.key,
        &account_context_key(account_id),
    )
    .unwrap_or_else(|e| {
        error!(
            "Failed to evaluate {}: {e}; the route stays off",
            SIGN_TRANSACTIONS_ENABLED.key
        );
        false
    })
}

/// The body of a 413 for a page over the cap. It is the standard error
/// envelope plus the cap, so the app can read it.
#[derive(Serialize)]
struct TooManyTransactionsBody {
    errors: [TooManyTransactionsError; 1],
    max_transactions: usize,
}

#[derive(Serialize)]
struct TooManyTransactionsError {
    category: &'static str,
    code: &'static str,
    detail: String,
}

/// Why the batch route answered before it signed anything.
#[derive(Debug, Error)]
pub enum SignTransactionsError {
    #[error(transparent)]
    Api(#[from] ApiError),
    #[error("A request holds at most {MAX_PSBTS_PER_PAGE} transactions")]
    TooManyTransactions,
    /// The account's active keyset changed while the page was signed. Every
    /// signature of the page is discarded; the app prepares the sweep again.
    #[error("The account's active keyset changed while signing; prepare the sweep again")]
    ActiveKeysetChanged,
}

impl From<SignTransactionError> for SignTransactionsError {
    fn from(error: SignTransactionError) -> Self {
        match error {
            SignTransactionError::Api(error) => SignTransactionsError::Api(error),
            SignTransactionError::ActiveKeysetChanged => SignTransactionsError::ActiveKeysetChanged,
        }
    }
}

impl From<SigningError> for SignTransactionsError {
    fn from(error: SigningError) -> Self {
        SignTransactionsError::Api(error.into())
    }
}

impl IntoResponse for SignTransactionsError {
    fn into_response(self) -> Response {
        match self {
            SignTransactionsError::Api(error) => error.into_response(),
            SignTransactionsError::TooManyTransactions => (
                StatusCode::PAYLOAD_TOO_LARGE,
                Json(TooManyTransactionsBody {
                    errors: [TooManyTransactionsError {
                        category: "INVALID_REQUEST_ERROR",
                        code: "REQUEST_ENTITY_TOO_LARGE",
                        detail: format!(
                            "A request holds at most {MAX_PSBTS_PER_PAGE} transactions"
                        ),
                    }],
                    max_transactions: MAX_PSBTS_PER_PAGE,
                }),
            )
                .into_response(),
            // The same 409 body as the single-transaction route.
            SignTransactionsError::ActiveKeysetChanged => {
                SignTransactionError::ActiveKeysetChanged.into_response()
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;
    use std::io::{Read, Write};
    use std::net::TcpListener;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::{Arc, Mutex};

    use bdk_utils::bdk::bitcoin::secp256k1;
    use bdk_utils::error::BdkUtilError;
    use database::ddb::{DatabaseError, DatabaseObject};
    use exchange_rate::error::ExchangeRateError;
    use feature_flags::config::Config;
    use transaction_verification::error::TransactionVerificationError;
    use types::account::identifiers::KeysetId;
    use wsm_rust_client::{SigningService, WsmClient};

    use super::*;
    use crate::spend_rules::errors::SpendRuleCheckErrors;
    use crate::util::MobilepayDatetimeError;

    fn rules(errors: Vec<SpendRuleCheckError>) -> SigningError {
        SigningError::SpendRuleCheckFailed(SpendRuleCheckErrors(errors))
    }

    fn rejected(code: RejectionCode) -> Classification {
        Classification::Rejected(code)
    }

    // ---- the wire format ----

    #[test]
    fn golden_json_signed() {
        let result = TransactionResult::signed(0, "abc123".to_string(), "cHNidP8=".to_string());
        assert_eq!(
            serde_json::to_string(&result).unwrap(),
            r#"{"index":0,"status":"signed","txid":"abc123","psbt":"cHNidP8="}"#
        );
    }

    #[test]
    fn golden_json_rejected() {
        let result = TransactionResult::rejected(1, RejectionCode::OutputsDontBelongToWallet);
        assert_eq!(
            serde_json::to_string(&result).unwrap(),
            r#"{"index":1,"status":"rejected","error":"OUTPUTS_DONT_BELONG_TO_WALLET"}"#
        );
    }

    #[test]
    fn golden_json_not_processed() {
        let result = TransactionResult::not_processed(2);
        assert_eq!(
            serde_json::to_string(&result).unwrap(),
            r#"{"index":2,"status":"not_processed"}"#
        );
    }

    #[test]
    fn golden_json_whole_response() {
        let response = SignTransactionsResponse {
            results: vec![
                TransactionResult::signed(0, "t".to_string(), "p".to_string()),
                TransactionResult::rejected(1, RejectionCode::InvalidPsbt),
                TransactionResult::not_processed(2),
            ],
        };
        let json = serde_json::to_string(&response).unwrap();
        assert_eq!(
            json,
            r#"{"results":[{"index":0,"status":"signed","txid":"t","psbt":"p"},{"index":1,"status":"rejected","error":"INVALID_PSBT"},{"index":2,"status":"not_processed"}]}"#
        );
        let parsed: SignTransactionsResponse = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed, response);
    }

    #[test]
    fn rejection_codes_serialize_as_screaming_snake_case() {
        let codes = [
            (RejectionCode::InvalidPsbt, "INVALID_PSBT"),
            (
                RejectionCode::OutputsDontBelongToWallet,
                "OUTPUTS_DONT_BELONG_TO_WALLET",
            ),
            (
                RejectionCode::InputsDontBelongToWallet,
                "INPUTS_DONT_BELONG_TO_WALLET",
            ),
            (
                RejectionCode::InvalidScriptPubkeys,
                "INVALID_SCRIPT_PUBKEYS",
            ),
            (RejectionCode::SanctionedAddress, "SANCTIONED_ADDRESS"),
            (RejectionCode::PsbtNotFullySigned, "PSBT_NOT_FULLY_SIGNED"),
        ];
        for (code, wire) in codes {
            assert_eq!(serde_json::to_value(code).unwrap(), wire);
        }
    }

    #[test]
    fn request_is_a_list_of_strings_and_ignores_unknown_fields() {
        let request: SignTransactionsRequest =
            serde_json::from_str(r#"{"psbts":["a","not a psbt"],"extra":1}"#).unwrap();
        assert_eq!(request.psbts, vec!["a", "not a psbt"]);
    }

    #[tokio::test]
    async fn too_many_transactions_body_is_exact() {
        let response = SignTransactionsError::TooManyTransactions.into_response();
        assert_eq!(response.status(), StatusCode::PAYLOAD_TOO_LARGE);
        let body = axum::body::to_bytes(response.into_body(), usize::MAX)
            .await
            .unwrap();
        assert_eq!(
            String::from_utf8(body.to_vec()).unwrap(),
            r#"{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"REQUEST_ENTITY_TOO_LARGE","detail":"A request holds at most 50 transactions"}],"max_transactions":50}"#
        );
    }

    #[tokio::test]
    async fn active_keyset_changed_body_is_the_single_route_body() {
        let response = SignTransactionsError::ActiveKeysetChanged.into_response();
        assert_eq!(response.status(), StatusCode::CONFLICT);
        let body = axum::body::to_bytes(response.into_body(), usize::MAX)
            .await
            .unwrap();
        assert_eq!(
            String::from_utf8(body.to_vec()).unwrap(),
            r#"{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"ACTIVE_KEYSET_CHANGED","detail":"The account's active keyset changed while signing; prepare the sweep again"}]}"#
        );
    }

    // ---- the classifier: every SigningError variant ----

    #[test]
    fn rejected_signing_errors() {
        let cases = [
            (
                SigningError::InvalidPsbt("bad".to_string()),
                RejectionCode::InvalidPsbt,
            ),
            (
                SigningError::InvalidKeysetType(KeysetId::gen().unwrap()),
                RejectionCode::InvalidPsbt,
            ),
            (
                SigningError::CannotBroadcastNonFullySignedPsbt,
                RejectionCode::PsbtNotFullySigned,
            ),
            (
                SigningError::TransactionVerificationRequired,
                RejectionCode::InvalidPsbt,
            ),
            (
                SigningError::TransactionVerification(TransactionVerificationError::Disabled),
                RejectionCode::InvalidPsbt,
            ),
            // A signed sweep above the fee-rate limit.
            (
                SigningError::SweepNotExtractable,
                RejectionCode::InvalidPsbt,
            ),
        ];
        for (error, code) in cases {
            assert_eq!(classify(&error, true), rejected(code), "{error}");
        }
    }

    #[test]
    fn retriable_signing_errors() {
        let psbt_parse_error = "not a psbt".parse::<Psbt>().unwrap_err();
        let cases = [
            SigningError::ServerSigningDisabled,
            SigningError::MobilePayDisabled,
            SigningError::BdkUtils(BdkUtilError::MalformedURI),
            SigningError::PsbtParsingFailed(psbt_parse_error),
            SigningError::NoSpendKeyset(KeysetId::gen().unwrap()),
            SigningError::NoActiveSpendKeyset,
            SigningError::MissingMobilePaySettings,
            SigningError::CouldNotGetSpendingRecords("x".to_string()),
            SigningError::ExchangeRate(ExchangeRateError::CacheRead),
            SigningError::DatabaseError(DatabaseError::FetchError(DatabaseObject::Account)),
            SigningError::MobilePayDatetimeError(MobilepayDatetimeError::DateMathError(
                "x".to_string(),
            )),
            SigningError::ConflictingKeysetType,
            SigningError::InvalidSigningMethodForStrategy,
            SigningError::SweepRequiresPrepareSweep,
            rules(vec![SpendRuleCheckError::ScreenerError]),
            // An empty list holds no verdict.
            rules(vec![]),
        ];
        for error in cases {
            assert_eq!(classify(&error, true), Classification::Retriable, "{error}");
            // The one-signature relabel applies to WSM errors only.
            assert_eq!(
                classify(&error, false),
                Classification::Retriable,
                "{error}"
            );
        }
    }

    // ---- the classifier: every rule failure ----

    #[test]
    fn each_rule_failure_has_a_code() {
        let cases = [
            (
                SpendRuleCheckError::BdkUtils("x".to_string()),
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::OutputsDontBelongToDestinationWallet,
                RejectionCode::OutputsDontBelongToWallet,
            ),
            (
                SpendRuleCheckError::PsbtInputsDontBelongToOriginWallet,
                RejectionCode::InputsDontBelongToWallet,
            ),
            (
                SpendRuleCheckError::InvalidScriptPubKeys,
                RejectionCode::InvalidScriptPubkeys,
            ),
            (
                SpendRuleCheckError::InputsOutputsBelongToSanctionedIndividuals,
                RejectionCode::SanctionedAddress,
            ),
            (
                SpendRuleCheckError::InvalidChaincodeDelegationPsbt("x".to_string()),
                RejectionCode::InvalidPsbt,
            ),
            // Rules a sweep never raises.
            (
                SpendRuleCheckError::PsbtOutputsBelongToOriginWallet,
                RejectionCode::OutputsDontBelongToWallet,
            ),
            (
                SpendRuleCheckError::SpendLimitExceeded(1, 2, 3),
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::ChangeLimitExceeded,
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::ChangeCommitmentRequired,
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::ChangeProofInvalid {
                    range_start: 0,
                    range_end: 1,
                },
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::ChangeIndexLimitExceeded {
                    max_change_index: 1,
                },
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::SpendLimitInactive,
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::CouldNotFetchSpendAmount("x".to_string()),
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::TransactionVerificationRequired,
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::InvalidCommitment,
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::InvalidTransactionVerificationGrant,
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::GenerateTransactionVerificationMessage,
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::CalculateChainedSighashes,
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::VerifyTransactionVerificationMessage(
                    secp256k1::Error::InvalidMessage,
                ),
                RejectionCode::InvalidPsbt,
            ),
        ];
        for (failure, code) in cases {
            let error = rules(vec![failure.clone()]);
            assert_eq!(classify(&error, true), rejected(code), "{failure}");
            // A rule failure keeps its code whatever the signatures look like.
            assert_eq!(classify(&error, false), rejected(code), "{failure}");
        }
    }

    #[test]
    fn sanctions_win_over_every_other_rule_failure() {
        let others = [
            SpendRuleCheckError::BdkUtils("x".to_string()),
            SpendRuleCheckError::OutputsDontBelongToDestinationWallet,
            SpendRuleCheckError::PsbtInputsDontBelongToOriginWallet,
            SpendRuleCheckError::InvalidScriptPubKeys,
            SpendRuleCheckError::ScreenerError,
        ];
        for other in others {
            for order in [0, 1] {
                let mut failures = vec![
                    other.clone(),
                    SpendRuleCheckError::InputsOutputsBelongToSanctionedIndividuals,
                ];
                if order == 1 {
                    failures.reverse();
                }
                assert_eq!(
                    classify(&rules(failures), true),
                    rejected(RejectionCode::SanctionedAddress),
                    "{other}"
                );
            }
        }
    }

    #[test]
    fn rule_failures_after_sanctions_follow_the_documented_order() {
        // After sanctions: invalid PSBT, outputs, inputs, script pubkeys.
        let in_priority_order = [
            (
                SpendRuleCheckError::BdkUtils("x".to_string()),
                RejectionCode::InvalidPsbt,
            ),
            (
                SpendRuleCheckError::OutputsDontBelongToDestinationWallet,
                RejectionCode::OutputsDontBelongToWallet,
            ),
            (
                SpendRuleCheckError::PsbtInputsDontBelongToOriginWallet,
                RejectionCode::InputsDontBelongToWallet,
            ),
            (
                SpendRuleCheckError::InvalidScriptPubKeys,
                RejectionCode::InvalidScriptPubkeys,
            ),
        ];
        for start in 0..in_priority_order.len() {
            // Every failure from `start` on, listed worst-priority first.
            let mut failures: Vec<_> = in_priority_order[start..]
                .iter()
                .rev()
                .map(|(failure, _)| failure.clone())
                .collect();
            failures.push(SpendRuleCheckError::ScreenerError);
            assert_eq!(
                classify(&rules(failures), true),
                rejected(in_priority_order[start].1)
            );
        }
        assert!(
            RejectionCode::InvalidScriptPubkeys.priority()
                < RejectionCode::PsbtNotFullySigned.priority()
        );
    }

    #[test]
    fn a_verdict_beats_a_screener_failure_and_a_lone_screener_failure_is_retriable() {
        assert_eq!(
            classify(
                &rules(vec![
                    SpendRuleCheckError::ScreenerError,
                    SpendRuleCheckError::OutputsDontBelongToDestinationWallet,
                ]),
                true
            ),
            rejected(RejectionCode::OutputsDontBelongToWallet)
        );
        assert_eq!(
            classify(
                &rules(vec![
                    SpendRuleCheckError::ScreenerError,
                    SpendRuleCheckError::ScreenerError,
                ]),
                true
            ),
            Classification::Retriable
        );
    }

    // ---- the classifier: WSM failures and the one-signature relabel ----

    /// A WSM client call that fails on the connection.
    async fn request_middleware_error() -> wsm_rust_client::Error {
        // Nothing listens on port 1.
        let client = WsmClient::new("http://127.0.0.1:1/").unwrap();
        client
            .sign_psbt("k", "d", "c", "p")
            .await
            .err()
            .expect("nothing listens on port 1")
    }

    /// A WSM client call whose 2xx reply cannot be decoded.
    async fn request_error() -> wsm_rust_client::Error {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut received = Vec::new();
            let mut buffer = [0u8; 4096];
            let (header_end, content_length) = loop {
                let read = stream.read(&mut buffer).unwrap();
                received.extend_from_slice(&buffer[..read]);
                let text = String::from_utf8_lossy(&received).to_string();
                if let Some(end) = text.find("\r\n\r\n") {
                    let length = text
                        .lines()
                        .find_map(|line| {
                            line.to_ascii_lowercase()
                                .strip_prefix("content-length:")
                                .map(|v| v.trim().parse::<usize>().unwrap())
                        })
                        .unwrap_or(0);
                    break (end + 4, length);
                }
            };
            while received.len() < header_end + content_length {
                let read = stream.read(&mut buffer).unwrap();
                received.extend_from_slice(&buffer[..read]);
            }
            stream
                .write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n[]",
                )
                .unwrap();
        });
        let client = WsmClient::new(&format!("http://{address}/")).unwrap();
        let error = client
            .sign_psbt("k", "d", "c", "p")
            .await
            .err()
            .expect("the reply is not a signed PSBT");
        server.join().unwrap();
        error
    }

    async fn all_wsm_errors() -> Vec<wsm_rust_client::Error> {
        let url_parse = WsmClient::new("not a url").expect_err("not a url");
        assert!(matches!(url_parse, wsm_rust_client::Error::URLParse(_)));
        let request = request_error().await;
        assert!(matches!(request, wsm_rust_client::Error::Request(_)));
        let middleware = request_middleware_error().await;
        assert!(matches!(
            middleware,
            wsm_rust_client::Error::RequestMiddleware(_)
        ));
        vec![
            url_parse,
            request,
            middleware,
            wsm_rust_client::Error::Wsm("500".to_string()),
            wsm_rust_client::Error::NotImplemented("x".to_string()),
            wsm_rust_client::Error::SerdeJson(
                serde_json::from_str::<u8>("x").expect_err("not a number"),
            ),
        ]
    }

    #[tokio::test]
    async fn every_wsm_error_is_retriable_for_a_one_signature_psbt() {
        for error in all_wsm_errors().await {
            let error = SigningError::PsbtSigning(error);
            assert_eq!(classify(&error, true), Classification::Retriable, "{error}");
        }
    }

    #[tokio::test]
    async fn every_wsm_error_is_rejected_for_a_psbt_without_one_signature_per_input() {
        for error in all_wsm_errors().await {
            let error = SigningError::PsbtSigning(error);
            assert_eq!(
                classify(&error, false),
                rejected(RejectionCode::InvalidPsbt),
                "{error}"
            );
        }
    }

    #[test]
    fn one_signature_check_reads_partial_signatures() {
        use bdk_utils::bdk::bitcoin::{
            absolute::LockTime, ecdsa, psbt::Input, secp256k1::Secp256k1, transaction::Version,
            Transaction, TxIn,
        };

        let secp = Secp256k1::new();
        let key = |seed: u8| {
            let secret = secp256k1::SecretKey::from_slice(&[seed; 32]).unwrap();
            bdk_utils::bdk::bitcoin::PublicKey::new(secp256k1::PublicKey::from_secret_key(
                &secp, &secret,
            ))
        };
        let signature = ecdsa::Signature::from_slice(&{
            let mut bytes = secp256k1::ecdsa::Signature::from_compact(&[1u8; 64])
                .unwrap()
                .serialize_der()
                .to_vec();
            bytes.push(1);
            bytes
        })
        .unwrap();

        let unsigned_tx = Transaction {
            version: Version::TWO,
            lock_time: LockTime::ZERO,
            input: vec![TxIn::default(), TxIn::default()],
            output: vec![],
        };
        let mut psbt = Psbt::from_unsigned_tx(unsigned_tx).unwrap();
        assert!(!has_one_signature_per_input(&psbt), "zero signatures");

        let one = |seed: u8| Input {
            partial_sigs: [(key(seed), signature)].into_iter().collect(),
            ..Default::default()
        };
        psbt.inputs = vec![one(1), one(2)];
        assert!(has_one_signature_per_input(&psbt));

        let mut two = one(1);
        two.partial_sigs.insert(key(3), signature);
        psbt.inputs = vec![one(1), two];
        assert!(!has_one_signature_per_input(&psbt), "two signatures");

        psbt.inputs = vec![one(1), Input::default()];
        assert!(!has_one_signature_per_input(&psbt), "one input unsigned");
    }

    // ---- a result for each outcome ----

    #[test]
    fn result_for_maps_each_outcome() {
        assert_eq!(
            result_for(4, Ok(("t".to_string(), "p".to_string())), true),
            TransactionResult::signed(4, "t".to_string(), "p".to_string())
        );
        assert_eq!(
            result_for(
                5,
                Err(SigningError::CannotBroadcastNonFullySignedPsbt),
                true
            ),
            TransactionResult::rejected(5, RejectionCode::PsbtNotFullySigned)
        );
        assert_eq!(
            result_for(6, Err(SigningError::ServerSigningDisabled), true),
            TransactionResult::not_processed(6)
        );
    }

    // ---- the result metric's tags ----

    #[test]
    fn result_tags_name_the_status_and_only_a_rejection_has_a_code() {
        assert_eq!(
            result_tags(&TransactionResult::signed(0, "t".to_string(), "p".to_string()).outcome),
            ("signed", None)
        );
        assert_eq!(
            result_tags(&TransactionResult::rejected(0, RejectionCode::SanctionedAddress).outcome),
            ("rejected", Some("SANCTIONED_ADDRESS"))
        );
        assert_eq!(
            result_tags(&TransactionResult::not_processed(0).outcome),
            ("not_processed", None)
        );
    }

    #[test]
    fn result_tags_match_the_wire_form() {
        let results = [
            TransactionResult::signed(0, "t".to_string(), "p".to_string()),
            TransactionResult::rejected(0, RejectionCode::InvalidPsbt),
            TransactionResult::not_processed(0),
        ];
        for result in results {
            let wire = serde_json::to_value(&result).unwrap();
            assert_eq!(wire["status"], result_tags(&result.outcome).0);
        }
    }

    #[test]
    fn rejection_code_tags_match_the_wire_form() {
        for code in [
            RejectionCode::InvalidPsbt,
            RejectionCode::OutputsDontBelongToWallet,
            RejectionCode::InputsDontBelongToWallet,
            RejectionCode::InvalidScriptPubkeys,
            RejectionCode::SanctionedAddress,
            RejectionCode::PsbtNotFullySigned,
        ] {
            assert_eq!(serde_json::to_value(code).unwrap(), code.as_str());
        }
    }

    // ---- the kill switch ----

    async fn flags(overrides: &[(&str, &str)]) -> FeatureFlagsService {
        let overrides: HashMap<String, String> = overrides
            .iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect();
        Config::new_with_overrides(overrides)
            .to_service()
            .await
            .expect("feature flags service")
    }

    #[tokio::test]
    async fn kill_switch_is_on_only_when_the_flag_is_true() {
        let account_id = AccountId::gen().unwrap();
        let key = SIGN_TRANSACTIONS_ENABLED.key;
        assert_eq!(key, "f8e-sign-transactions-enabled");

        assert!(sign_transactions_enabled(
            &flags(&[(key, "true")]).await,
            &account_id
        ));
        assert!(!sign_transactions_enabled(
            &flags(&[(key, "false")]).await,
            &account_id
        ));
        // Missing.
        assert!(!sign_transactions_enabled(&flags(&[]).await, &account_id));
        // The wrong type.
        assert!(!sign_transactions_enabled(
            &flags(&[(key, "yes please")]).await,
            &account_id
        ));
        assert!(!sign_transactions_enabled(
            &flags(&[(key, "1.5")]).await,
            &account_id
        ));
    }

    // ---- the windowed runner ----

    #[tokio::test]
    async fn runner_has_at_most_three_in_flight() {
        let in_flight = Arc::new(AtomicUsize::new(0));
        let most_in_flight = Arc::new(AtomicUsize::new(0));

        let results = run_windowed(0..10usize, SIGN_WINDOW, |item| {
            let in_flight = in_flight.clone();
            let most_in_flight = most_in_flight.clone();
            async move {
                let now = in_flight.fetch_add(1, Ordering::SeqCst) + 1;
                most_in_flight.fetch_max(now, Ordering::SeqCst);
                for _ in 0..5 {
                    tokio::task::yield_now().await;
                }
                in_flight.fetch_sub(1, Ordering::SeqCst);
                item
            }
        })
        .await;

        assert_eq!(results, (0..10).collect::<Vec<_>>());
        assert_eq!(most_in_flight.load(Ordering::SeqCst), 3);
        assert_eq!(in_flight.load(Ordering::SeqCst), 0);
    }

    #[tokio::test]
    async fn runner_keeps_request_order_when_completion_order_is_reversed() {
        let completed = Arc::new(Mutex::new(Vec::new()));

        let results = run_windowed(0..6usize, SIGN_WINDOW, |item| {
            let completed = completed.clone();
            async move {
                // Within a window of three, the later item yields fewer times,
                // so it finishes first.
                for _ in 0..(SIGN_WINDOW - item % SIGN_WINDOW) * 3 {
                    tokio::task::yield_now().await;
                }
                completed.lock().unwrap().push(item);
                item * 10
            }
        })
        .await;

        assert_eq!(results, vec![0, 10, 20, 30, 40, 50]);
        let completed = completed.lock().unwrap().clone();
        assert_ne!(
            completed,
            vec![0, 1, 2, 3, 4, 5],
            "the test must complete items out of order"
        );
        assert_eq!(&completed[..3], &[2, 1, 0]);
    }

    #[tokio::test]
    async fn runner_continues_after_a_failing_item() {
        let results = run_windowed(0..7usize, SIGN_WINDOW, |item| async move {
            tokio::task::yield_now().await;
            if item % 3 == 1 {
                Err(format!("item {item} failed"))
            } else {
                Ok(item)
            }
        })
        .await;

        assert_eq!(
            results,
            vec![
                Ok(0),
                Err("item 1 failed".to_string()),
                Ok(2),
                Ok(3),
                Err("item 4 failed".to_string()),
                Ok(5),
                Ok(6),
            ]
        );
    }

    #[tokio::test]
    async fn runner_with_no_items_returns_nothing() {
        let results: Vec<usize> =
            run_windowed(Vec::<usize>::new(), SIGN_WINDOW, |item| async move { item }).await;
        assert!(results.is_empty());
    }
}
