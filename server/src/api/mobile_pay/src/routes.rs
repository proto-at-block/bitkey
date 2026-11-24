use std::str::FromStr;
use std::sync::Arc;

use axum::http::StatusCode;
use axum::{
    extract::{Path, State},
    response::{IntoResponse, Response},
    routing::{delete, get, post, put},
    Json, Router,
};
use serde::{Deserialize, Serialize};
use serde_with::{base64::Base64, serde_as};
use thiserror::Error;
use time::OffsetDateTime;
use tracing::{error, instrument, warn};
use utoipa::{OpenApi, ToSchema};

use account::hardware_verification::hardware_verification_enforced;
use account::service::{
    FetchAccountInput, FetchAndUpdateSpendingLimitInput, Service as AccountService,
};
use authn_authz::{Action, Authorization, AuthorizationRequirements};
use bdk_utils::{
    bdk::bitcoin::psbt::Psbt, bdk::bitcoin::secp256k1::PublicKey, generate_electrum_rpc_uris,
    TransactionBroadcasterTrait,
};
use errors::{ApiError, ErrorCode::NoSpendingLimitExists};
use exchange_rate::service::Service as ExchangeRateService;
use experimentation::claims::ExperimentationClaims;
use feature_flags::{flag::ContextKey, service::Service as FeatureFlagsService};
use http_server::{
    router::RouterBuilder,
    swagger::{SwaggerEndpoint, Url},
};
use privileged_action::service::{
    authorize_privileged_action::{
        AuthorizePrivilegedActionInput, AuthorizePrivilegedActionOutput,
        PrivilegedActionRequestValidatorBuilder,
    },
    Service as PrivilegedActionService,
};
use screener::service::Service as ScreenerService;
use transaction_verification::service::Service as TransactionVerificationService;
use types::{
    account::{
        entities::FullAccount,
        identifiers::{AccountId, KeysetId},
        money::Money,
        spend_limit::SpendingLimit,
        spending::{AttestedHardwareSerial, SpendingKeyDefinition},
    },
    currencies::{
        Currency,
        CurrencyCode::{self, BTC},
    },
    privileged_action::{
        router::generic::{
            AuthorizationStrategyOutput, DelayAndNotifyOutput, PendingPrivilegedActionResponse,
            PrivilegedActionInstanceOutput, PrivilegedActionRequest, PrivilegedActionResponse,
        },
        shared::PrivilegedActionType,
    },
    transaction_verification::router::TransactionVerificationGrantView,
};
use userpool::userpool::UserPoolService;
use wsm_rust_client::{SigningService, WsmClient};

use crate::{
    daily_spend_record::service::Service as DailySpendRecordService,
    entities::Settings,
    error::SigningError,
    get_mobile_pay_spending_record, metrics as mobile_pay_metrics, require_fee_inclusive_history,
    sats_for_limit,
    sign_transactions::{
        sign_page, sign_transactions_enabled, RejectionCode, SignTransactionsError,
        SignTransactionsRequest, SignTransactionsResponse, TransactionOutcome, TransactionResult,
        MAX_PSBTS_PER_PAGE,
    },
    signed_psbt_cache::service::Service as SignedPsbtCacheService,
    signing_processor::SigningProcessor,
    signing_strategies::{
        determine_signing_method, PrepareSweepFromAccountInput, PreparedSweep,
        SigningStrategyFactory,
    },
    util::total_sats_spent_today,
    SERVER_SIGNING_ENABLED,
};

#[derive(Clone, Deserialize)]
pub struct Config {
    pub use_local_currency_exchange: bool,
    pub wik_pub_key: PublicKey,
    #[serde(default)]
    pub change_commitment_enforcement: crate::change_commitment::EnforcementMode,
}

#[derive(Clone, axum_macros::FromRef)]
pub struct RouteState(
    pub Config,
    pub WsmClient,
    pub AccountService,
    pub UserPoolService,
    pub Arc<dyn TransactionBroadcasterTrait>,
    pub DailySpendRecordService,
    pub ExchangeRateService,
    pub SignedPsbtCacheService,
    pub FeatureFlagsService,
    pub Arc<ScreenerService>,
    pub TransactionVerificationService,
    pub repository::anti_replay::AntiReplayRepository,
    pub PrivilegedActionService,
);

impl RouterBuilder for RouteState {
    fn account_authed_router(&self) -> Router {
        Router::new()
            .route(
                "/api/accounts/:account_id/keysets/:keyset_id/sign-transaction",
                post(sign_transaction_with_keyset),
            )
            .route(
                "/api/accounts/:account_id/keysets/:keyset_id/sign-transactions",
                post(sign_transactions_with_keyset),
            )
            .route(
                "/api/accounts/:account_id/generate-partial-signatures",
                post(generate_partial_signatures_with_key_share),
            )
            .route(
                "/api/accounts/:account_id/mobile-pay",
                put(setup_mobile_pay_for_account),
            )
            .route(
                "/api/accounts/:account_id/mobile-pay",
                get(get_mobile_pay_for_account),
            )
            .route(
                "/api/accounts/:account_id/mobile-pay",
                delete(delete_mobile_pay_for_account),
            )
            .route_layer(
                mobile_pay_metrics::FACTORY
                    .route_layer(mobile_pay_metrics::FACTORY_NAME.to_owned()),
            )
            .with_state(self.to_owned())
    }
}

impl From<RouteState> for SwaggerEndpoint {
    fn from(_: RouteState) -> Self {
        (
            Url::new("Mobile Pay", "/docs/mobilepay/openapi.json"),
            ApiDoc::openapi(),
        )
    }
}

#[derive(OpenApi)]
#[openapi(
    paths(
        sign_transaction_with_keyset,
        sign_transactions_with_keyset,
        setup_mobile_pay_for_account,
        get_mobile_pay_for_account,
    ),
    components(
        schemas(CurrencyCode, SpendingLimit, Settings, Money, MobilePaySetupRequest, MobilePaySetupResponse, SignTransactionData, SignTransactionResponse, SignTransactionsRequest, SignTransactionsResponse, SignTransactionsOkResponse, PendingPrivilegedActionResponse, PrivilegedActionInstanceOutput, AuthorizationStrategyOutput, DelayAndNotifyOutput, PrivilegedActionType, TransactionResult, TransactionOutcome, RejectionCode)
    ),
    tags(
        (name = "Mobile Pay", description = "Spend Limits & Transaction Signing")
    )
)]
struct ApiDoc;

// The handler returns `PrivilegedActionResponse<SignTransactionsResponse>`.
// utoipa 4 documents that generic enum's `Completed` arm as an unresolved `T`,
// so this enum, which is never constructed, documents the same untagged layout.
/// The privileged-action `Pending` response while a hardware serial check is
/// pending, or one result per PSBT.
#[derive(Serialize, ToSchema)]
#[serde(untagged)]
#[allow(dead_code)]
enum SignTransactionsOkResponse {
    Pending(PendingPrivilegedActionResponse),
    Completed(SignTransactionsResponse),
}

#[derive(Debug, Serialize, Deserialize, ToSchema, Default)]
#[serde(rename_all = "snake_case")]
pub struct SignTransactionData {
    pub psbt: String,
    #[serde(default)]
    pub grant: Option<TransactionVerificationGrantView>,
}

#[derive(Serialize, Deserialize, ToSchema)]
pub struct SignTransactionResponse {
    pub tx: String,
}

#[instrument(
    skip(
        wsm_client,
        config,
        daily_spend_record_service,
        signed_psbt_cache_service,
        exchange_rate_service,
        feature_flags_service,
        screener_service,
        transaction_broadcaster,
        context_key,
        full_account,
        request
    ),
    fields(keyset_id, active_keyset_id)
)]
async fn sign_transaction_maybe_broadcast_impl(
    full_account: &FullAccount,
    keyset_id: &KeysetId,
    wsm_client: WsmClient,
    config: Config,
    request: SignTransactionData,
    transaction_broadcaster: Arc<dyn TransactionBroadcasterTrait>,
    daily_spend_record_service: DailySpendRecordService,
    exchange_rate_service: ExchangeRateService,
    signed_psbt_cache_service: SignedPsbtCacheService,
    feature_flags_service: FeatureFlagsService,
    screener_service: Arc<ScreenerService>,
    context_key: Option<ContextKey>,
) -> Result<SignTransactionResponse, ApiError> {
    // At the earliest opportunity, we block the request if mobile pay is disabled by feature flag.
    if !SERVER_SIGNING_ENABLED
        .resolver(&feature_flags_service)
        .resolve()
    {
        return Err(SigningError::ServerSigningDisabled.into());
    }

    tracing::Span::current().record(
        "active_keyset_id",
        full_account.active_keyset_id.to_string(),
    );
    tracing::Span::current().record("keyset_id", keyset_id.to_string());

    let psbt = Psbt::from_str(&request.psbt).map_err(SigningError::from)?;

    let rpc_uris = generate_electrum_rpc_uris(&feature_flags_service, context_key.clone());

    let signing_processor = SigningProcessor::new(
        Arc::new(wsm_client),
        feature_flags_service.clone(),
        transaction_broadcaster,
    );

    let signing_strategy_factory = SigningStrategyFactory::new(
        signing_processor,
        screener_service,
        exchange_rate_service,
        daily_spend_record_service,
        signed_psbt_cache_service,
        feature_flags_service,
    );

    let signing_strategy = signing_strategy_factory
        .construct_strategy(
            full_account,
            config,
            keyset_id,
            psbt.clone(),
            request.grant,
            &rpc_uris,
            context_key,
        )
        .await?;

    let signed_psbt = signing_strategy.execute().await?;
    Ok(SignTransactionResponse {
        tx: signed_psbt.to_string(),
    })
}

#[instrument(
    err,
    level = "INFO",
    skip(
        account_service,
        wsm_client,
        config,
        daily_spend_record_service,
        exchange_rate_service,
        signed_psbt_cache_service,
        request,
        feature_flags_service,
        screener_service,
        transaction_verification_service,
        privileged_action_service
    )
)]
#[utoipa::path(
    post,
    path = "/api/accounts/{account_id}/keysets/{keyset_id}/sign-transaction",
    params(
        ("account_id" = AccountId, Path, description = "AccountId"),
        ("keyset_id" = KeySetId, Path, description = "KeysetId"),
    ),
    request_body = SignTransactionData,
    responses(
        (status = 200, description = "Transaction was validated and signed with the server key in the specified keyset", body=SignTransactionResponse),
        (status = 400, description = "Transaction didn't pass spend rules"),
        (status = 404, description = "Account could not be found"),
        (status = 409, description = "The account's active keyset changed while a sweep was being signed (code ACTIVE_KEYSET_CHANGED); prepare the sweep again")
    ),
)]
async fn sign_transaction_with_keyset(
    Path((account_id, keyset_id)): Path<(AccountId, KeysetId)>,
    State(account_service): State<AccountService>,
    State(wsm_client): State<WsmClient>,
    State(config): State<Config>,
    State(transaction_broadcaster): State<Arc<dyn TransactionBroadcasterTrait>>,
    State(daily_spend_record_service): State<DailySpendRecordService>,
    State(exchange_rate_service): State<ExchangeRateService>,
    State(signed_psbt_cache_service): State<SignedPsbtCacheService>,
    State(feature_flags_service): State<FeatureFlagsService>,
    State(screener_service): State<Arc<ScreenerService>>,
    State(transaction_verification_service): State<TransactionVerificationService>,
    State(privileged_action_service): State<PrivilegedActionService>,
    experimentation_claims: ExperimentationClaims,
    Json(request): Json<SignTransactionData>,
) -> Result<Json<PrivilegedActionResponse<SignTransactionResponse>>, SignTransactionError> {
    // Block disabled server-signing before any side effects — otherwise
    // the OOBA gate below could initiate a hardware-verification action
    // (record + email) for a co-sign that can never proceed. Mirrors the
    // same check in sign_transaction_maybe_broadcast_impl.
    if !SERVER_SIGNING_ENABLED
        .resolver(&feature_flags_service)
        .resolve()
    {
        return Err(SigningError::ServerSigningDisabled.into());
    }

    let full_account = account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account_id,
        })
        .await
        .map_err(ApiError::from)?;

    // Signing the active keyset is a mobile-pay spend; any other keyset is a
    // sweep into the active keyset.
    if full_account.active_keyset_id != keyset_id {
        let prepared = match prepare_sweep_for_account(PrepareSweepForAccountInput {
            full_account: &full_account,
            keyset_id: &keyset_id,
            privileged_action_service: &privileged_action_service,
            feature_flags_service: &feature_flags_service,
            experimentation_claims: &experimentation_claims,
            wsm_client,
            transaction_broadcaster,
            screener_service,
        })
        .await?
        {
            SweepPreparation::Ready(prepared) => prepared,
            SweepPreparation::Pending(pending) => return Ok(Json(pending)),
        };

        let psbt = Psbt::from_str(&request.psbt).map_err(SigningError::from)?;
        // The app broadcasts the signed sweep itself, so it is only returned.
        let signed_psbt =
            sign_sweep_for_account(&account_service, &account_id, &prepared, psbt).await?;

        return Ok(Json(PrivilegedActionResponse::Completed(
            SignTransactionResponse {
                tx: signed_psbt.to_string(),
            },
        )));
    }

    let context_key = experimentation_claims.account_context_key().ok();

    let response = sign_transaction_maybe_broadcast_impl(
        &full_account,
        &keyset_id,
        wsm_client,
        config,
        request,
        transaction_broadcaster,
        daily_spend_record_service,
        exchange_rate_service,
        signed_psbt_cache_service,
        feature_flags_service,
        screener_service,
        context_key,
    )
    .await?;

    Ok(Json(PrivilegedActionResponse::Completed(response)))
}

/// Co-signs a page of sweep PSBTs from the keyset in the path into the
/// account's active keyset.
///
/// The sweep is prepared once for the page. Each PSBT then gets its own
/// result, in request order: `signed`, `rejected` (it will never be signed),
/// or `not_processed` (it was not signed and is safe to send again). An error
/// on one PSBT never fails the page.
///
/// After the page is signed, the account is read once more. If its active
/// keyset is no longer the destination the sweep was prepared for, every
/// signature of the page is discarded and the answer is 409
/// `ACTIVE_KEYSET_CHANGED`, the same as on the single-transaction route.
#[instrument(
    err,
    level = "INFO",
    skip(
        account_service,
        wsm_client,
        transaction_broadcaster,
        feature_flags_service,
        screener_service,
        privileged_action_service,
        experimentation_claims,
        request
    )
)]
#[utoipa::path(
    post,
    path = "/api/accounts/{account_id}/keysets/{keyset_id}/sign-transactions",
    params(
        ("account_id" = AccountId, Path, description = "AccountId"),
        ("keyset_id" = KeySetId, Path, description = "KeysetId of the sweep source"),
    ),
    request_body = SignTransactionsRequest,
    responses(
        (status = 200, description = "One result per PSBT, in request order, or, while a hardware serial check is pending, the privileged-action `Pending` response with no results", body = SignTransactionsOkResponse),
        (status = 400, description = "The page is empty, or the keyset is the active keyset"),
        (status = 403, description = "Server signing is disabled, or this route is switched off"),
        (status = 404, description = "The account or the keyset could not be found"),
        (status = 409, description = "The account's active keyset changed while the page was signed; no signature is returned, prepare the sweep again"),
        (status = 413, description = "The page holds more transactions than the cap"),
        (status = 500, description = "Server error, including a failed account read after signing; no signature is returned"),
    ),
)]
#[allow(clippy::too_many_arguments)]
async fn sign_transactions_with_keyset(
    Path((account_id, keyset_id)): Path<(AccountId, KeysetId)>,
    State(account_service): State<AccountService>,
    State(wsm_client): State<WsmClient>,
    State(transaction_broadcaster): State<Arc<dyn TransactionBroadcasterTrait>>,
    State(feature_flags_service): State<FeatureFlagsService>,
    State(screener_service): State<Arc<ScreenerService>>,
    State(privileged_action_service): State<PrivilegedActionService>,
    experimentation_claims: ExperimentationClaims,
    Json(request): Json<SignTransactionsRequest>,
) -> Result<Json<PrivilegedActionResponse<SignTransactionsResponse>>, SignTransactionsError> {
    // The checks on the page itself come first: none of them reads the
    // account or starts any work. The switch is the first of the handler's
    // checks, so a route that is off answers the same whatever the page holds.
    // (The request body is parsed before the handler runs, so a malformed or
    // oversized body is answered by the extractor first.)
    if !sign_transactions_enabled(&feature_flags_service, &account_id) {
        return Err(ApiError::GenericForbidden(
            "Signing transactions is currently disabled".to_string(),
        )
        .into());
    }
    if request.psbts.len() > MAX_PSBTS_PER_PAGE {
        return Err(SignTransactionsError::TooManyTransactions);
    }
    if request.psbts.is_empty() {
        return Err(ApiError::GenericBadRequest(
            "A request needs at least one transaction".to_string(),
        )
        .into());
    }
    mobile_pay_metrics::SIGN_TRANSACTIONS_PAGE_SIZE.record(request.psbts.len() as u64, &[]);

    // Like the single-transaction route, block disabled server signing before
    // anything reads the account or starts work.
    if !SERVER_SIGNING_ENABLED
        .resolver(&feature_flags_service)
        .resolve()
    {
        return Err(SigningError::ServerSigningDisabled.into());
    }

    // One account read per page. `prepare_sweep_for_account` reports an
    // unknown keyset as a server error, like the single-transaction route.
    // This route answers 404, so check first.
    let full_account = account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account_id,
        })
        .await
        .map_err(ApiError::from)?;
    if !full_account.spending_keysets.contains_key(&keyset_id) {
        return Err(ApiError::GenericNotFound(format!(
            "Account doesn't have requested keyset: {keyset_id}"
        ))
        .into());
    }

    let prepared = match prepare_sweep_for_account(PrepareSweepForAccountInput {
        full_account: &full_account,
        keyset_id: &keyset_id,
        privileged_action_service: &privileged_action_service,
        feature_flags_service: &feature_flags_service,
        experimentation_claims: &experimentation_claims,
        wsm_client,
        transaction_broadcaster,
        screener_service,
    })
    .await?
    {
        SweepPreparation::Ready(prepared) => prepared,
        SweepPreparation::Pending(PrivilegedActionResponse::Pending(pending)) => {
            return Ok(Json(PrivilegedActionResponse::Pending(pending)));
        }
        SweepPreparation::Pending(PrivilegedActionResponse::Completed(_)) => {
            return Err(ApiError::GenericInternalApplicationError(
                "A pending sweep carried a completed response".to_string(),
            )
            .into());
        }
    };

    let results = sign_page(&account_service, &account_id, &prepared, request.psbts).await?;

    Ok(Json(PrivilegedActionResponse::Completed(
        SignTransactionsResponse { results },
    )))
}

/// Why the sign-transaction route did not return a signed transaction.
#[derive(Debug, Error)]
pub enum SignTransactionError {
    #[error(transparent)]
    Api(#[from] ApiError),
    /// The account's active keyset changed after the sweep was prepared. The
    /// signature is discarded; the caller prepares the sweep again.
    #[error("The account's active keyset changed while signing; prepare the sweep again")]
    ActiveKeysetChanged,
}

impl From<SigningError> for SignTransactionError {
    fn from(error: SigningError) -> Self {
        SignTransactionError::Api(error.into())
    }
}

#[derive(Serialize)]
struct ActiveKeysetChangedBody {
    errors: [ActiveKeysetChangedError; 1],
}

#[derive(Serialize)]
struct ActiveKeysetChangedError {
    category: &'static str,
    code: &'static str,
    detail: String,
}

impl IntoResponse for SignTransactionError {
    fn into_response(self) -> Response {
        match self {
            SignTransactionError::Api(error) => error.into_response(),
            SignTransactionError::ActiveKeysetChanged => (
                StatusCode::CONFLICT,
                Json(ActiveKeysetChangedBody {
                    errors: [ActiveKeysetChangedError {
                        category: "INVALID_REQUEST_ERROR",
                        code: "ACTIVE_KEYSET_CHANGED",
                        detail: SignTransactionError::ActiveKeysetChanged.to_string(),
                    }],
                }),
            )
                .into_response(),
        }
    }
}

/// Sign one sweep PSBT and return the signed PSBT. This is how a caller that
/// signs a single PSBT releases a sweep signature (the single endpoint).
///
/// 1. [`PreparedSweep::sign_one`] checks the sweep rules, gets the WSM
///    signature, and refuses a signed sweep that does not extract (a fee rate
///    above the limit).
/// 2. [`ensure_destination_still_active`] refuses the signature if the account
///    rotated its active keyset since the sweep was prepared.
///
/// On any error the signed PSBT is dropped. It does not broadcast.
///
/// A caller that signs a page of PSBTs from one [`PreparedSweep`] uses
/// [`crate::sign_transactions::sign_page`] instead: `sign_one` for each PSBT,
/// then the check once after the page. A signature must never be returned
/// without one of the two.
pub async fn sign_sweep_for_account(
    account_service: &AccountService,
    account_id: &AccountId,
    prepared: &PreparedSweep,
    psbt: Psbt,
) -> Result<Psbt, SignTransactionError> {
    let signed_psbt = prepared.sign_one(psbt).await?.psbt();
    ensure_destination_still_active(account_service, account_id, prepared).await?;
    Ok(signed_psbt)
}

/// Check, after a sweep is signed and before the signature is returned, that
/// the account's active keyset is still the destination the sweep was
/// prepared for. A [`PreparedSweep`] signs toward the active keyset it read at
/// prepare time, so an account that rotated in between would get a signature
/// for a keyset that is no longer active.
///
/// There are two valid ways to call it. One PSBT: use
/// [`sign_sweep_for_account`], which signs and then runs this check. A page:
/// call [`PreparedSweep::sign_one`] for each PSBT and this function once after
/// the last signature and before any signature is returned, which is what
/// [`crate::sign_transactions::sign_page`] does.
///
/// Reads the account once. Fails closed: if the read fails, the error is
/// returned and the caller must not return the signature.
pub async fn ensure_destination_still_active(
    account_service: &AccountService,
    account_id: &AccountId,
    prepared: &PreparedSweep,
) -> Result<(), SignTransactionError> {
    let current = account_service
        .fetch_full_account(FetchAccountInput { account_id })
        .await
        .map_err(ApiError::from)?;

    let destination = prepared.destination_keyset_id().ok_or_else(|| {
        ApiError::GenericInternalApplicationError(
            "The prepared sweep has no destination keyset".to_string(),
        )
    })?;

    if current.active_keyset_id != *destination {
        warn!(
            %account_id,
            destination_keyset_id = %destination,
            active_keyset_id = %current.active_keyset_id,
            "Refused a signed sweep: the active keyset changed while signing"
        );
        return Err(SignTransactionError::ActiveKeysetChanged);
    }

    Ok(())
}

/// Result of preparing a sweep.
pub enum SweepPreparation {
    /// Ready to sign. For one PSBT, call [`sign_sweep_for_account`]. For a
    /// page, call [`crate::sign_transactions::sign_page`]: it signs each PSBT
    /// with [`PreparedSweep::sign_one`] and runs
    /// [`ensure_destination_still_active`] once after the page.
    Ready(Box<PreparedSweep>),
    /// The hardware-serial gate applies. One `VerifyHardwareSerial` privileged
    /// action was started (or the pending one reused), and nothing can be
    /// signed until it completes.
    Pending(PrivilegedActionResponse<SignTransactionResponse>),
}

/// Inputs for [`prepare_sweep`].
pub struct PrepareSweepInput<'a> {
    pub account_id: &'a AccountId,
    /// The sweep source: the keyset being swept away from. The destination
    /// is the account's active keyset.
    pub keyset_id: &'a KeysetId,
    pub account_service: &'a AccountService,
    pub privileged_action_service: &'a PrivilegedActionService,
    pub feature_flags_service: &'a FeatureFlagsService,
    pub experimentation_claims: &'a ExperimentationClaims,
    pub wsm_client: WsmClient,
    /// Never called on the sweep path: the server does not broadcast sweeps.
    /// Required only because `SigningProcessor::new` takes a broadcaster.
    pub transaction_broadcaster: Arc<dyn TransactionBroadcasterTrait>,
    pub screener_service: Arc<ScreenerService>,
}

/// Prepare once for a sweep from `keyset_id` into the account's active
/// keyset: check the server-signing switch, load the account, run the
/// hardware-serial gate, pick the sweep type and set up the destination check.
/// None of this reads a PSBT.
///
/// Returns [`SweepPreparation::Pending`] when the hardware-serial gate applies.
/// Returns an error (400) when `keyset_id` is the active keyset, because that
/// is a mobile-pay spend, not a sweep.
pub async fn prepare_sweep(input: PrepareSweepInput<'_>) -> Result<SweepPreparation, ApiError> {
    if !SERVER_SIGNING_ENABLED
        .resolver(input.feature_flags_service)
        .resolve()
    {
        return Err(SigningError::ServerSigningDisabled.into());
    }

    let full_account = input
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: input.account_id,
        })
        .await?;

    prepare_sweep_for_account(PrepareSweepForAccountInput {
        full_account: &full_account,
        keyset_id: input.keyset_id,
        privileged_action_service: input.privileged_action_service,
        feature_flags_service: input.feature_flags_service,
        experimentation_claims: input.experimentation_claims,
        wsm_client: input.wsm_client,
        transaction_broadcaster: input.transaction_broadcaster,
        screener_service: input.screener_service,
    })
    .await
}

struct PrepareSweepForAccountInput<'a> {
    full_account: &'a FullAccount,
    keyset_id: &'a KeysetId,
    privileged_action_service: &'a PrivilegedActionService,
    feature_flags_service: &'a FeatureFlagsService,
    experimentation_claims: &'a ExperimentationClaims,
    wsm_client: WsmClient,
    transaction_broadcaster: Arc<dyn TransactionBroadcasterTrait>,
    screener_service: Arc<ScreenerService>,
}

/// The part of [`prepare_sweep`] after the account is loaded. The
/// hardware-serial gate runs here, before [`PreparedSweep::new`], so nothing
/// that can sign is returned while the gate applies.
async fn prepare_sweep_for_account(
    input: PrepareSweepForAccountInput<'_>,
) -> Result<SweepPreparation, ApiError> {
    if let Some(pending) = maybe_initiate_hardware_verification(
        input.privileged_action_service,
        input.feature_flags_service,
        input.experimentation_claims,
        input.full_account,
        input.keyset_id,
    )
    .await?
    {
        return Ok(SweepPreparation::Pending(pending));
    }

    let context_key = input.experimentation_claims.account_context_key().ok();
    let rpc_uris = generate_electrum_rpc_uris(input.feature_flags_service, context_key.clone());

    let signing_processor = SigningProcessor::new(
        Arc::new(input.wsm_client),
        input.feature_flags_service.clone(),
        input.transaction_broadcaster,
    );

    let prepared = PreparedSweep::new(PrepareSweepFromAccountInput {
        full_account: input.full_account,
        keyset_id: input.keyset_id,
        signing_processor,
        rpc_uris,
        screener_service: input.screener_service,
        feature_flags_service: input.feature_flags_service.clone(),
        context_key,
    })?;

    Ok(SweepPreparation::Ready(Box::new(prepared)))
}

/// Returns `Some(Pending)` when the request is a sweep that must be
/// gated behind hardware-serial OOBA, after initiating the
/// `VerifyHardwareSerial` privileged action. Returns `None` when no
/// gating applies and the caller should proceed with normal cosigning.
///
/// Gates only when ALL hold: the signing method is a sweep, the account
/// is enrolled (`hardware_verification_required`), the LD kill switch is
/// on, and the destination (active) keyset's attestation is `Pending`.
/// The kill switch fails closed here: with an enrolled, pending sweep the
/// non-flag state already says "enforce", so an unresolvable switch keeps the
/// OOBA gate up (returns `Pending`, not a hard block) rather than letting an
/// unverified sweep through during an LD outage.
async fn maybe_initiate_hardware_verification(
    privileged_action_service: &PrivilegedActionService,
    feature_flags_service: &FeatureFlagsService,
    experimentation_claims: &ExperimentationClaims,
    full_account: &FullAccount,
    signing_keyset_id: &KeysetId,
) -> Result<Option<PrivilegedActionResponse<SignTransactionResponse>>, ApiError> {
    if !full_account.hardware_verification_required {
        return Ok(None);
    }
    if !determine_signing_method(full_account, signing_keyset_id)?.is_sweep() {
        return Ok(None);
    }
    let destination_pending = full_account
        .active_spending_keyset()
        .and_then(|k| k.optional_private_multi_sig())
        .and_then(|k| k.attested_hardware_serial.as_ref())
        .is_some_and(AttestedHardwareSerial::is_pending);
    if !destination_pending {
        return Ok(None);
    }
    // Account-keyed context so a missing app-installation header can't
    // dodge the kill switch.
    let context_key =
        experimentation_claims.overridden_account_context_key(full_account.id.clone());
    if !hardware_verification_enforced(feature_flags_service, &context_key) {
        return Ok(None);
    }

    let authorize_result: AuthorizePrivilegedActionOutput<(), SignTransactionResponse> =
        privileged_action_service
            .authorize_privileged_action(AuthorizePrivilegedActionInput::<(), ApiError> {
                account_id: &full_account.id,
                privileged_action_definition: &PrivilegedActionType::VerifyHardwareSerial.into(),
                // No stored request payload — the confirm handler resolves
                // the target keyset via `account.active_spending_keyset()`.
                privileged_action_request: &PrivilegedActionRequest::Initiate(()),
                request_validator: PrivilegedActionRequestValidatorBuilder::default().build()?,
            })
            .await?;

    match authorize_result {
        AuthorizePrivilegedActionOutput::Pending(response) => Ok(Some(response)),
        AuthorizePrivilegedActionOutput::Authorized(()) => {
            Err(ApiError::GenericInternalApplicationError(
                "VerifyHardwareSerial should require out-of-band authorization".to_string(),
            ))
        }
    }
}

#[serde_as]
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct GeneratePartialSignaturesRequest {
    #[serde_as(as = "Base64")]
    pub sealed_request: Vec<u8>,
    #[serde_as(as = "Base64")]
    pub noise_session: Vec<u8>,
}

#[serde_as]
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct GeneratePartialSignaturesResponse {
    #[serde_as(as = "Base64")]
    pub sealed_response: Vec<u8>,
}

/// Generates partial signatures for a Software Account.
///
/// This endpoint consumes a sealed request containing: (1) A base64-encoded PSBT, and (2) A list of
/// public signing commitments for each of the inputs in the PSBT. It returns a sealed response
/// containing the partial signatures, which the App would be responsible for aggregating, finalizing,
/// and broadcasting.
#[utoipa::path(
    post,
    path = "/api/accounts/:account_id/generate-partial-signatures",
    params(
        ("account_id" = AccountId, Path, description = "AccountId"),
    ),
    request_body = GeneratePartialSignaturesRequest,
    responses(
        (status = 200, description = "Partial signatures were generated for client", body=GeneratePartialSignaturesResponse),
        (status = 404, description = "An active key definition was not found for the account."),
        (status = 500, description = "Failed to generate partial signatures in WSM"),
    ),
)]
#[instrument(err, level = "INFO", skip(account_service, wsm_client, request,))]
async fn generate_partial_signatures_with_key_share(
    Path(account_id): Path<AccountId>,
    State(account_service): State<AccountService>,
    State(wsm_client): State<WsmClient>,
    Json(request): Json<GeneratePartialSignaturesRequest>,
) -> Result<Json<GeneratePartialSignaturesResponse>, ApiError> {
    let account = account_service
        .fetch_software_account(FetchAccountInput {
            account_id: &account_id,
        })
        .await?;

    let active_key_definition_id =
        account
            .active_key_definition_id
            .ok_or(ApiError::GenericNotFound(
                "Active key definition id not found. Was distributed key completed?".to_string(),
            ))?;

    let Some(key_definition) = account
        .spending_key_definitions
        .get(&active_key_definition_id)
    else {
        return Err(ApiError::GenericNotFound(
            "Key definition not found".to_string(),
        ));
    };

    let SpendingKeyDefinition::DistributedKey(distributed_key) = key_definition else {
        return Err(ApiError::GenericBadRequest(
            "Key definition is not a distributed key".to_string(),
        ));
    };

    let wsm_response = wsm_client
        .generate_partial_signatures(
            &active_key_definition_id.to_string(),
            distributed_key.network.into(),
            request.sealed_request,
            request.noise_session,
        )
        .await
        .map_err(|e| {
            let msg = "Failed to generate partial signatures in WSM";
            error!("{msg}: {e}");
            ApiError::GenericInternalApplicationError(msg.to_string())
        })?;

    Ok(Json(GeneratePartialSignaturesResponse {
        sealed_response: wsm_response.sealed_response,
    }))
}

#[derive(Clone, Debug, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub struct MobilePaySetupRequest {
    pub limit: SpendingLimit,
    /// BCP 47 locale tag for formatting the action proof value.
    /// When present, the server formats the money amount for verification.
    /// When absent (old clients), falls back to raw "{amount} {currency}" format.
    #[serde(default)]
    pub locale: Option<String>,
}

#[derive(Debug, Serialize, Deserialize, ToSchema, PartialEq)]
#[serde(rename_all = "snake_case")]
pub struct MobilePaySetupResponse {}

#[utoipa::path(
    put,
    path = "/api/accounts/{account_id}/mobile-pay",
    params(
        ("account_id" = AccountId, Path, description = "AccountId"),
    ),
    request_body = MobilePaySetupRequest,
    responses(
        (status = 200, description = "Mobile Pay Spend Limit was successfully set", body=MobilePaySetupResponse),
        (status = 404, description = "Account could not be found")
    ),
)]
async fn setup_mobile_pay_for_account(
    Path(account_id): Path<AccountId>,
    State(config): State<Config>,
    State(feature_flags): State<FeatureFlagsService>,
    State(account_service): State<AccountService>,
    State(anti_replay_repository): State<repository::anti_replay::AntiReplayRepository>,
    auth: Authorization,
    Json(request): Json<MobilePaySetupRequest>,
) -> Result<Json<MobilePaySetupResponse>, ApiError> {
    setup_mobile_pay(
        config,
        feature_flags,
        account_id,
        account_service,
        anti_replay_repository,
        auth,
        request,
    )
    .await
}

#[instrument(
    err,
    skip(
        config,
        feature_flags,
        account_service,
        anti_replay_repository,
        request,
        auth
    )
)]
async fn setup_mobile_pay(
    config: Config,
    feature_flags: FeatureFlagsService,
    account_id: AccountId,
    account_service: AccountService,
    anti_replay_repository: repository::anti_replay::AntiReplayRepository,
    auth: Authorization,
    request: MobilePaySetupRequest,
) -> Result<Json<MobilePaySetupResponse>, ApiError> {
    // Fetch account to get hardware type for auth mechanism enforcement
    let full_account = account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account_id,
        })
        .await?;
    let hardware_type = full_account
        .active_hardware_type()
        .map_err(|e| ApiError::GenericInternalApplicationError(e.to_string()))?;

    // Check even before replay-cache success: a historical setup receipt must
    // not bypass enrollment after active-keyset replacement or state loss.
    if let Some(types::account::spending::SpendingKeyset::PrivateMultiSig(keyset)) =
        full_account.active_spending_keyset()
    {
        if crate::change_commitment::enforced(
            &feature_flags,
            &account_id,
            config.change_commitment_enforcement,
        ) {
            crate::change_commitment::require_commitment(keyset).map_err(|error| {
                crate::change_commitment::api_error(&error).expect("commitment error")
            })?;
        }
    }

    let action_proof_value = match &request.locale {
        Some(tag) => request
            .limit
            .amount
            .format_display(&types::account::money::MoneyLocale::from_bcp47(tag)),
        None => request.limit.amount.to_action_proof_value(),
    };

    let result = AuthorizationRequirements::new(Action::SetSpendWithoutHardware, hardware_type)
        .value(action_proof_value)
        .extra("currency", request.limit.amount.currency_code.to_string())
        .execute(&auth, &anti_replay_repository, |_ctx| async move {
            if !Currency::supported_currency_codes().contains(&request.limit.amount.currency_code) {
                return Err(ApiError::GenericForbidden(
                    "valid supported currency required to setup mobile pay".to_string(),
                ));
            }

            account_service
                .fetch_and_update_spend_limit(FetchAndUpdateSpendingLimitInput {
                    account_id: &account_id,
                    new_spending_limit: Some(request.limit),
                })
                .await?;

            Ok::<_, ApiError>(MobilePaySetupResponse {})
        })
        .await?;

    Ok(Json(result))
}

/// Response body representing the current state of the user's Mobile Pay setup.
#[derive(Debug, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub struct GetMobilePayResponse {
    // TODO [W-6166]: Remove extraneous fields here kept for EXT beta backward-compatibility.
    spent: Money,
    available: Money,
    limit: SpendingLimit,
    mobile_pay: Option<MobilePayConfiguration>,
}

impl GetMobilePayResponse {
    pub fn new(mobile_pay: Option<MobilePayConfiguration>) -> Self {
        match mobile_pay {
            None => Self::default(),
            Some(config) => Self {
                spent: config.clone().spent,
                available: config.clone().available,
                limit: config.clone().limit,
                mobile_pay: Some(config),
            },
        }
    }

    pub fn mobile_pay(&self) -> Option<&MobilePayConfiguration> {
        self.mobile_pay.as_ref()
    }
}

impl Default for GetMobilePayResponse {
    fn default() -> Self {
        Self {
            spent: Money {
                amount: 0,
                currency_code: BTC,
            },
            available: Money {
                amount: 0,
                currency_code: BTC,
            },
            limit: SpendingLimit {
                active: false,
                amount: Money {
                    amount: 0,
                    currency_code: BTC,
                },
                time_zone_offset: time::UtcOffset::UTC,
            },
            mobile_pay: None,
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub struct MobilePayConfiguration {
    /// Amount the user has spent so far.
    pub spent: Money,
    /// Amount that is available for the user to spend using Mobile Pay today.
    pub available: Money,
    /// The configured Mobile Pay limit the user has set.
    pub limit: SpendingLimit,
}

#[instrument(
    err,
    skip(
        account_service,
        config,
        daily_spend_record_service,
        exchange_rate_service,
        feature_flags_service,
    )
)]
#[utoipa::path(
    get,
    path = "/api/accounts/{account_id}/mobile-pay",
    params(
        ("account_id" = AccountId, Path, description = "AccountId"),
    ),
    responses(
        (status = 200, description = "The account's Mobile Pay settings are returned", body=MobilePaySetupResponse),
        (status = 404, description = "Account or mobile pay settings not found")
    ),
)]
async fn get_mobile_pay_for_account(
    Path(account_id): Path<AccountId>,
    State(account_service): State<AccountService>,
    State(config): State<Config>,
    State(daily_spend_record_service): State<DailySpendRecordService>,
    State(exchange_rate_service): State<ExchangeRateService>,
    State(feature_flags_service): State<FeatureFlagsService>,
) -> Result<Json<GetMobilePayResponse>, ApiError> {
    let full_account = account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account_id,
        })
        .await?;

    // If limit doesn't exist, return GetMobilePayResponse with None.
    let Some(limit) = full_account.spending_limit else {
        return Ok(Json(GetMobilePayResponse::default()));
    };

    let limit_in_sats = match limit.amount.currency_code {
        BTC => limit.clone(),
        _ => SpendingLimit {
            active: limit.active,
            amount: Money {
                amount: sats_for_limit(&limit, &config, &exchange_rate_service)
                    .await
                    .map_err(|_| {
                        ApiError::GenericInternalApplicationError(
                            "Could not convert limit to sats".to_string(),
                        )
                    })?,
                currency_code: BTC,
            },
            time_zone_offset: limit.time_zone_offset,
        },
    };

    let spending_history =
        get_mobile_pay_spending_record(&account_id, &daily_spend_record_service).await?;
    let total_spent = total_sats_spent_today(
        &spending_history.spending_entries(),
        &limit,
        OffsetDateTime::now_utc(),
        require_fee_inclusive_history(&feature_flags_service, &account_id),
    )
    .map_err(ApiError::GenericBadRequest)?;

    let response = GetMobilePayResponse::new(Some(MobilePayConfiguration {
        spent: Money {
            amount: total_spent,
            currency_code: BTC,
        },
        available: Money {
            amount: limit_in_sats.amount.amount.saturating_sub(total_spent),
            currency_code: BTC,
        },
        limit,
    }));

    Ok(Json(response))
}

#[instrument(err, skip(account_service))]
#[utoipa::path(
    delete,
    path = "/api/accounts/{account_id}/mobile-pay",
    params(
        ("account_id" = AccountId, Path, description = "AccountId"),
    ),
    responses(
        (status = 200, description = "The account's Mobile Pay is disabled"),
        (status = 404, description = "Account or mobile pay settings not found")
    ),
)]
async fn delete_mobile_pay_for_account(
    Path(account_id): Path<AccountId>,
    State(account_service): State<AccountService>,
) -> Result<(), ApiError> {
    let full_account = account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account_id,
        })
        .await?;

    let spending_limit = full_account.spending_limit.clone().ok_or_else(|| {
        let msg = "Account does not have mobile pay set up.";
        ApiError::Specific {
            code: NoSpendingLimitExists,
            detail: Some(msg.to_owned()),
            field: None,
        }
    })?;

    account_service
        .fetch_and_update_spend_limit(FetchAndUpdateSpendingLimitInput {
            account_id: &account_id,
            new_spending_limit: Some(SpendingLimit {
                active: false,
                ..spending_limit
            }),
        })
        .await?;

    Ok(())
}

#[cfg(test)]
mod api_doc_tests {
    use utoipa::OpenApi;

    #[test]
    fn batch_route_documents_both_200_bodies() {
        let doc = serde_json::to_value(super::ApiDoc::openapi()).unwrap();
        let ok = &doc["paths"]["/api/accounts/{account_id}/keysets/{keyset_id}/sign-transactions"]
            ["post"]["responses"]["200"]["content"]["application/json"]["schema"]["$ref"];
        assert_eq!(ok, "#/components/schemas/SignTransactionsOkResponse");

        let schemas = &doc["components"]["schemas"];
        let variants: Vec<&str> = schemas["SignTransactionsOkResponse"]["oneOf"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v["$ref"].as_str().unwrap())
            .collect();
        assert_eq!(
            variants,
            [
                "#/components/schemas/PendingPrivilegedActionResponse",
                "#/components/schemas/SignTransactionsResponse",
            ]
        );
        for name in [
            "PendingPrivilegedActionResponse",
            "PrivilegedActionInstanceOutput",
            "AuthorizationStrategyOutput",
            "DelayAndNotifyOutput",
            "PrivilegedActionType",
            "SignTransactionsResponse",
        ] {
            assert!(schemas[name].is_object(), "{name} is not registered");
        }
    }
}
