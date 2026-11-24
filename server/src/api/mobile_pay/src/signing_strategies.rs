use crate::daily_spend_record::entities::DailySpendingRecord;
use crate::daily_spend_record::service::Service as DailySpendRecordService;
use crate::entities::{Features, MobilePayTransaction, Settings, TransactionVerificationFeatures};
use crate::error::SigningError;
use crate::metrics::{
    APP_ID_KEY, COSIGN_SUCCESS, KEYSET_TYPE_KEY, LEGACY_VALUE, MOBILE_PAY_VALUE, PRIVATE_VALUE,
    SIGNING_STRATEGY_KEY, SWEEP_VALUE,
};
use crate::routes::Config;
use crate::signed_psbt_cache::service::Service as SignedPsbtCacheService;
use crate::signing_processor::state::{Initialized, Validated};
use crate::signing_processor::{
    Broadcaster, Signer, SigningMethod, SigningProcessor, SigningValidator,
};
use crate::spend_rules::errors::SpendRuleCheckErrors;
use crate::spend_rules::SpendRuleSet;
use crate::{
    get_mobile_pay_spending_record, require_fee_inclusive_history, sats_for_limit,
    sats_for_threshold, MobilePaySpendingRecord, DEFAULT_CHANGE_CAP_USD,
    MOBILE_PAY_CHANGE_CAP_ENABLED, MOBILE_PAY_CHANGE_CAP_USD,
};
use async_trait::async_trait;
use bdk_utils::bdk::bitcoin::{
    psbt::{ExtractTxError, Psbt},
    secp256k1::PublicKey,
    Network,
};
use bdk_utils::bdk::Wallet;
use bdk_utils::{ChaincodeDelegationCollaboratorWallet, ElectrumRpcUris};
use exchange_rate::service::Service as ExchangeRateService;
use feature_flags::flag::{evaluate_flag_value, ContextKey};
use feature_flags::service::Service as FeatureFlagsService;
use instrumentation::metrics::KeyValue;
use instrumentation::middleware::CLIENT_REQUEST_CONTEXT;
use screener::service::Service as ScreenerService;
use std::sync::Arc;
use tracing::{error, instrument, warn};
use transaction_verification::gating::{account_context_key, transaction_verification_enabled};
use types::account::entities::{Account, FullAccount, TransactionVerificationPolicy};
use types::account::identifiers::{AccountId, KeysetId};
use types::account::money::Money;
use types::account::spending::{PrivateMultiSigSpendingKeyset, SpendingKeyset};
use types::currencies::CurrencyCode;
use types::transaction_verification::router::TransactionVerificationGrantView;

#[async_trait]
pub trait SigningStrategy: Sync + Send {
    async fn execute(self: Box<Self>) -> Result<Psbt, SigningError>;
}

pub struct MobilePaySigningStrategy {
    rpc_uris: ElectrumRpcUris,
    network: Network,
    signing_method: SigningMethod,
    keyset_id: KeysetId,
    signer: SigningProcessor<Validated>,
    today_spending_record: DailySpendingRecord,
    spend_already_recorded: bool,
    signed_psbt_cache_service: SignedPsbtCacheService,
    daily_spend_record_service: DailySpendRecordService,
}

impl MobilePaySigningStrategy {
    // Only the factory may construct this strategy after commitment preflight.
    fn new(
        account: &Account,
        signing_validator: SigningProcessor<Initialized>,
        unsigned_psbt: Psbt,
        signing_method: SigningMethod,
        keyset_id: KeysetId,
        rpc_uris: &ElectrumRpcUris,
        network: Network,
        features: &Features,
        mobile_pay_spending_record: MobilePaySpendingRecord,
        screener_service: Arc<ScreenerService>,
        signed_psbt_cache_service: SignedPsbtCacheService,
        daily_spend_record_service: DailySpendRecordService,
        feature_flags_service: FeatureFlagsService,
        transaction_verification_features: Option<TransactionVerificationFeatures>,
        context_key: Option<ContextKey>,
    ) -> Result<Self, SigningError> {
        let mut today_spending_record = mobile_pay_spending_record.today.clone();
        // bundle up yesterday and today's spending records for spend rule checking
        let spending_entries = mobile_pay_spending_record.spending_entries();
        let txid = unsigned_psbt.unsigned_tx.compute_txid();
        let spend_already_recorded = spending_entries.iter().any(|entry| entry.txid == txid);

        let signer = match &signing_method {
            SigningMethod::LegacyMobilePay { source_descriptor } => {
                let unsynced_source_wallet = source_descriptor.generate_wallet(false, rpc_uris)?;

                let transaction =
                    MobilePayTransaction::new(&unsynced_source_wallet, &unsigned_psbt);
                let processor = signing_validator.validate(
                    &unsigned_psbt,
                    SpendRuleSet::mobile_pay(
                        account,
                        transaction.clone(),
                        &unsynced_source_wallet,
                        features,
                        &spending_entries,
                        screener_service,
                        transaction_verification_features,
                        feature_flags_service,
                        context_key,
                    ),
                )?;
                // Update the daily spending record object with the PSBT. Will be persisted after signing.
                today_spending_record
                    .update_with_transaction(&transaction)
                    .map_err(|error| SpendRuleCheckErrors(vec![error]))?;

                processor
            }
            SigningMethod::PrivateMobilePay { source_keyset } => {
                let collaborator_wallet: ChaincodeDelegationCollaboratorWallet =
                    source_keyset.clone().into();

                let transaction = MobilePayTransaction::new(&collaborator_wallet, &unsigned_psbt);
                let processor = signing_validator.validate(
                    &unsigned_psbt,
                    SpendRuleSet::mobile_pay_v2(
                        account,
                        transaction.clone(),
                        source_keyset,
                        features,
                        &spending_entries,
                        screener_service,
                        transaction_verification_features,
                        feature_flags_service,
                        context_key,
                    ),
                )?;

                today_spending_record
                    .update_with_transaction(&transaction)
                    .map_err(|error| SpendRuleCheckErrors(vec![error]))?;

                processor
            }
            _ => return Err(SigningError::InvalidSigningMethodForStrategy),
        };

        Ok(Self {
            rpc_uris: rpc_uris.clone(),
            network,
            signing_method,
            keyset_id,
            signer,
            today_spending_record,
            spend_already_recorded,
            signed_psbt_cache_service,
            daily_spend_record_service,
        })
    }

    fn emit_success_metric(&self) {
        let keyset_type = match self.signing_method {
            SigningMethod::LegacyMobilePay { .. }
            | SigningMethod::LegacySweep { .. }
            | SigningMethod::MigrationSweep { .. } => LEGACY_VALUE,
            SigningMethod::PrivateMobilePay { .. }
            | SigningMethod::PrivateSweep { .. }
            | SigningMethod::InheritanceDowngradeSweep { .. } => PRIVATE_VALUE,
        };

        let mut attributes = vec![
            KeyValue::new(SIGNING_STRATEGY_KEY, MOBILE_PAY_VALUE),
            KeyValue::new(KEYSET_TYPE_KEY, keyset_type),
        ];

        if let Ok(Some(app_id)) = CLIENT_REQUEST_CONTEXT.try_with(|c| c.app_id.clone()) {
            attributes.push(KeyValue::new(APP_ID_KEY, app_id));
        }

        COSIGN_SUCCESS.add(1, &attributes);
    }
}

#[async_trait]
impl SigningStrategy for MobilePaySigningStrategy {
    async fn execute(self: Box<MobilePaySigningStrategy>) -> Result<Psbt, SigningError> {
        let mut broadcaster = self
            .signer
            .sign_transaction(&self.rpc_uris, &self.signing_method, &self.keyset_id)
            .await?;

        let signed_psbt = broadcaster.finalized_psbt();
        let txid = signed_psbt.unsigned_tx.compute_txid();

        let cache_hit = self.signed_psbt_cache_service.get(txid).await?.is_some();
        if !self.spend_already_recorded {
            // The spending record is authoritative. A cache entry can exist without a matching
            // record if an earlier request lost an optimistic-lock race, so charge the spend
            // independently of the cache state and before writing a new cache entry.
            self.daily_spend_record_service
                .save_daily_spending_record(self.today_spending_record.clone())
                .await?;
        }

        if !cache_hit {
            self.signed_psbt_cache_service
                .put(signed_psbt.clone())
                .await?;
        }

        // Keep the charge and cache entry if broadcast fails. The broadcast result is ambiguous,
        // and another request may have successfully broadcast the same signed transaction. A
        // later retry deduplicates the charge by txid.
        broadcaster.broadcast_transaction(&self.rpc_uris, self.network)?;

        self.emit_success_metric();

        Ok(signed_psbt)
    }
}

pub struct RecoverySweepSigningStrategy<T> {
    rpc_uris: ElectrumRpcUris,
    signer: T,
    signing_method: SigningMethod,
    network: Network,
    keyset_id: KeysetId,
}

impl<T> RecoverySweepSigningStrategy<T>
where
    T: Signer,
{
    pub fn new<U>(
        account: &Account,
        signing_validator: U,
        unsigned_psbt: &Psbt,
        signing_method: SigningMethod,
        network: Network,
        keyset_id: KeysetId,
        rpc_uris: &ElectrumRpcUris,
        screener_service: Arc<ScreenerService>,
        feature_flags_service: FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> Result<Self, SigningError>
    where
        U: SigningValidator<SigningProcessor = T>,
    {
        let rule_inputs = SweepRuleInputs::new(&signing_method, rpc_uris)?;
        let signer = signing_validator.validate(
            unsigned_psbt,
            rule_inputs.spend_rule_set(
                account,
                screener_service,
                feature_flags_service,
                context_key,
            ),
        )?;

        Ok(Self {
            rpc_uris: rpc_uris.clone(),
            signer,
            signing_method,
            network,
            keyset_id,
        })
    }

    fn emit_success_metric(&self) {
        emit_sweep_success_metric(&self.signing_method);
    }
}

#[async_trait]
impl<T> SigningStrategy for RecoverySweepSigningStrategy<T>
where
    T: Signer + Send + Sync,
{
    async fn execute(self: Box<Self>) -> Result<Psbt, SigningError> {
        let mut broadcaster = self
            .signer
            .sign_transaction(&self.rpc_uris, &self.signing_method, &self.keyset_id)
            .await?;

        self.emit_success_metric();

        broadcaster.broadcast_transaction(&self.rpc_uris, self.network)?;

        Ok(broadcaster.finalized_psbt())
    }
}

/// Count one co-signed sweep. Emitted after the WSM signature and before any
/// broadcast, once per signed sweep.
fn emit_sweep_success_metric(signing_method: &SigningMethod) {
    let keyset_type = match signing_method {
        SigningMethod::LegacyMobilePay { .. }
        | SigningMethod::LegacySweep { .. }
        | SigningMethod::MigrationSweep { .. } => LEGACY_VALUE,
        SigningMethod::PrivateMobilePay { .. }
        | SigningMethod::PrivateSweep { .. }
        | SigningMethod::InheritanceDowngradeSweep { .. } => PRIVATE_VALUE,
    };

    let mut attributes = vec![
        KeyValue::new(SIGNING_STRATEGY_KEY, SWEEP_VALUE),
        KeyValue::new(KEYSET_TYPE_KEY, keyset_type),
    ];

    if let Ok(Some(app_id)) = CLIENT_REQUEST_CONTEXT.try_with(|c| c.app_id.clone()) {
        attributes.push(KeyValue::new(APP_ID_KEY, app_id));
    }

    COSIGN_SUCCESS.add(1, &attributes);
}

/// What the sweep rules need about the source and destination keysets, built
/// once per sweep from the [`SigningMethod`]. It does not read any PSBT.
///
/// This type owns no [`SpendRuleSet`]. `SpendRuleSet` is not `Send`, so it is
/// built from this value and checked inside one synchronous call per
/// transaction (see [`PreparedSweep::sign_one`]).
// Built once per prepare, so the variant size difference does not matter.
#[allow(clippy::large_enum_variant)]
enum SweepRuleInputs {
    Legacy {
        source_wallet: Wallet,
        destination_wallet: Wallet,
    },
    Private {
        source_keyset: PrivateMultiSigSpendingKeyset,
        destination_keyset: PrivateMultiSigSpendingKeyset,
    },
    Migration {
        source_wallet: Wallet,
        destination_keyset: PrivateMultiSigSpendingKeyset,
    },
    InheritanceDowngrade {
        source_keyset: PrivateMultiSigSpendingKeyset,
        destination_wallet: Wallet,
    },
}

impl SweepRuleInputs {
    fn new(
        signing_method: &SigningMethod,
        rpc_uris: &ElectrumRpcUris,
    ) -> Result<Self, SigningError> {
        match signing_method {
            SigningMethod::LegacySweep {
                source_descriptor,
                active_descriptor,
            } => {
                let source_wallet = source_descriptor.generate_wallet(false, rpc_uris)?;
                // W-9888: the PSBT has no derivation path information for sweep outputs, so the
                // destination check derives the first 1000 addresses on each keychain and compares
                // them one by one (`is_psbt_addressed_to_wallet`). Deriving addresses does not need
                // chain data, so no Electrum scan is needed here.
                let destination_wallet = active_descriptor.generate_wallet(false, rpc_uris)?;
                Ok(Self::Legacy {
                    source_wallet,
                    destination_wallet,
                })
            }
            SigningMethod::PrivateSweep {
                source_keyset,
                active_keyset,
            } => Ok(Self::Private {
                source_keyset: source_keyset.clone(),
                destination_keyset: active_keyset.clone(),
            }),
            SigningMethod::MigrationSweep {
                source_descriptor,
                active_keyset,
            } => Ok(Self::Migration {
                source_wallet: source_descriptor.generate_wallet(false, rpc_uris)?,
                destination_keyset: active_keyset.clone(),
            }),
            SigningMethod::InheritanceDowngradeSweep {
                source_keyset,
                active_descriptor,
            } => {
                // W-9888: the PSBT has no derivation path information for sweep outputs, so the
                // destination check derives the first 1000 addresses on each keychain and compares
                // them one by one (`is_psbt_addressed_to_wallet`). Deriving addresses does not need
                // chain data, so no Electrum scan is needed here.
                let destination_wallet = active_descriptor.generate_wallet(false, rpc_uris)?;
                Ok(Self::InheritanceDowngrade {
                    source_keyset: source_keyset.clone(),
                    destination_wallet,
                })
            }
            SigningMethod::LegacyMobilePay { .. } | SigningMethod::PrivateMobilePay { .. } => {
                Err(SigningError::InvalidSigningMethodForStrategy)
            }
        }
    }

    fn spend_rule_set<'a>(
        &'a self,
        account: &'a Account,
        screener_service: Arc<ScreenerService>,
        feature_flags_service: FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> SpendRuleSet<'a> {
        match self {
            Self::Legacy {
                source_wallet,
                destination_wallet,
            } => SpendRuleSet::legacy_sweep(
                account,
                source_wallet,
                destination_wallet,
                screener_service,
                feature_flags_service,
                context_key,
            ),
            Self::Private {
                source_keyset,
                destination_keyset,
            } => SpendRuleSet::private_sweep(
                account,
                source_keyset,
                destination_keyset,
                screener_service,
                feature_flags_service,
                context_key,
            ),
            Self::Migration {
                source_wallet,
                destination_keyset,
            } => SpendRuleSet::migration_sweep(
                account,
                source_wallet,
                destination_keyset,
                screener_service,
                feature_flags_service,
                context_key,
            ),
            Self::InheritanceDowngrade {
                source_keyset,
                destination_wallet,
            } => SpendRuleSet::inheritance_downgrade_sweep(
                account,
                source_keyset,
                destination_wallet,
                screener_service,
                feature_flags_service,
                context_key,
            ),
        }
    }
}

/// The parts of one sweep co-sign request that do not read the PSBT: the
/// sweep type, the account snapshot and the rule inputs (the
/// destination-check setup). Get it once from [`crate::routes::prepare_sweep`],
/// then sign a single PSBT with [`crate::routes::sign_sweep_for_account`], or a
/// page of PSBTs with [`crate::sign_transactions::sign_page`].
///
/// It holds a snapshot of the account taken at prepare time and no account,
/// privileged-action or experimentation service, so signing never reloads the
/// account or re-runs the hardware-serial gate. It is `Send + Sync`, so it can
/// be shared across async tasks (for example behind an `Arc`).
///
/// The snapshot also fixes the destination: the account's active keyset when
/// the sweep was prepared. Neither this type nor [`PreparedSweep::sign_one`]
/// checks that it is still active. A caller must not return a signature
/// without that check. There are two valid patterns:
///
/// - One PSBT: [`crate::routes::sign_sweep_for_account`], which runs `sign_one`
///   and then [`crate::routes::ensure_destination_still_active`].
/// - A page: `sign_one` for each PSBT, then `ensure_destination_still_active`
///   once after the last one and before any signature is returned
///   ([`crate::sign_transactions::sign_page`]).
pub struct PreparedSweep {
    account: Account,
    signing_processor: SigningProcessor<Initialized>,
    signing_method: SigningMethod,
    rule_inputs: SweepRuleInputs,
    keyset_id: KeysetId,
    rpc_uris: ElectrumRpcUris,
    screener_service: Arc<ScreenerService>,
    feature_flags_service: FeatureFlagsService,
    context_key: Option<ContextKey>,
}

/// Inputs for [`PreparedSweep::new`].
pub(crate) struct PrepareSweepFromAccountInput<'a> {
    pub(crate) full_account: &'a FullAccount,
    /// The sweep source: the keyset being swept away from. The destination
    /// is the account's active keyset.
    pub(crate) keyset_id: &'a KeysetId,
    pub(crate) signing_processor: SigningProcessor<Initialized>,
    pub(crate) rpc_uris: ElectrumRpcUris,
    pub(crate) screener_service: Arc<ScreenerService>,
    pub(crate) feature_flags_service: FeatureFlagsService,
    pub(crate) context_key: Option<ContextKey>,
}

impl PreparedSweep {
    /// Prepare a sweep from an account that is already loaded. Returns
    /// [`SigningError::InvalidSigningMethodForStrategy`] when `keyset_id` is
    /// the active keyset (that is a mobile-pay spend, not a sweep).
    ///
    /// Crate-private on purpose: this does not run the hardware-serial gate.
    /// Outside this crate the only way to get a `PreparedSweep` is
    /// [`crate::routes::prepare_sweep`], which runs the gate first.
    pub(crate) fn new(input: PrepareSweepFromAccountInput<'_>) -> Result<Self, SigningError> {
        let PrepareSweepFromAccountInput {
            full_account,
            keyset_id,
            signing_processor,
            rpc_uris,
            screener_service,
            feature_flags_service,
            context_key,
        } = input;

        let signing_method = determine_signing_method(full_account, keyset_id)?;
        if !signing_method.is_sweep() {
            return Err(SigningError::InvalidSigningMethodForStrategy);
        }

        let rule_inputs = SweepRuleInputs::new(&signing_method, &rpc_uris)?;

        Ok(Self {
            account: full_account.clone().into(),
            signing_processor,
            signing_method,
            rule_inputs,
            keyset_id: keyset_id.to_owned(),
            rpc_uris,
            screener_service,
            feature_flags_service,
            context_key,
        })
    }

    /// Check the sweep rules for one PSBT, get the WSM signature, finalize, and
    /// check that the signed PSBT extracts to a transaction (fee rate at most
    /// [`Psbt::DEFAULT_MAX_FEE_RATE`]). Returns
    /// [`SigningError::SweepNotExtractable`], and no signature, when it does not.
    /// Does not broadcast: the app broadcasts the signed sweep.
    ///
    /// Does not check that the destination is still the account's active
    /// keyset. Before returning a signature to a client, a caller must either
    /// call [`crate::routes::sign_sweep_for_account`] (this method, then the
    /// check, for one PSBT), or call this method for each PSBT of a page and
    /// then [`crate::routes::ensure_destination_still_active`] once, after the
    /// last signature and before returning any of them
    /// ([`crate::sign_transactions::sign_page`]).
    #[instrument(skip_all, fields(keyset_id = %self.keyset_id))]
    pub async fn sign_one(&self, psbt: Psbt) -> Result<SignedSweep, SigningError> {
        let validated = self.validate(&psbt)?;

        let signed = validated
            .sign_transaction(&self.rpc_uris, &self.signing_method, &self.keyset_id)
            .await?;

        let psbt = signed.finalized_psbt();
        if !sweep_is_extractable(&psbt, &self.keyset_id) {
            return Err(SigningError::SweepNotExtractable);
        }

        emit_sweep_success_metric(&self.signing_method);

        Ok(SignedSweep { psbt })
    }

    /// The keyset the sweep pays into: the account's active keyset when the
    /// sweep was prepared. `None` only if the snapshot is not a full account,
    /// which [`PreparedSweep::new`] never builds.
    pub fn destination_keyset_id(&self) -> Option<&KeysetId> {
        match &self.account {
            Account::Full(full_account) => Some(&full_account.active_keyset_id),
            Account::Software(_) | Account::Lite(_) => None,
        }
    }

    /// Builds the `SpendRuleSet` (not `Send`) and checks it in one synchronous
    /// call, so it is never held across an `.await`.
    fn validate(&self, psbt: &Psbt) -> Result<SigningProcessor<Validated>, SigningError> {
        self.signing_processor.validate(
            psbt,
            self.rule_inputs.spend_rule_set(
                &self.account,
                self.screener_service.clone(),
                self.feature_flags_service.clone(),
                self.context_key.clone(),
            ),
        )
    }
}

/// Whether the signed sweep extracts to a transaction. This is the
/// only fee-rate limit on a sweep: [`Psbt::extract_tx`] refuses a fee rate above
/// [`Psbt::DEFAULT_MAX_FEE_RATE`], an input with no value, and outputs that
/// exceed the inputs. It runs on a clone, so the PSBT is not changed.
///
/// When it does not, the reason is logged (the fee rate, when there is one),
/// with no transaction and no address.
fn sweep_is_extractable(psbt: &Psbt, keyset_id: &KeysetId) -> bool {
    let Err(extract_error) = psbt.clone().extract_tx() else {
        return true;
    };

    match &extract_error {
        ExtractTxError::AbsurdFeeRate { fee_rate, .. } => warn!(
            %keyset_id,
            fee_rate_sat_per_vb = fee_rate.to_sat_per_vb_ceil(),
            max_fee_rate_sat_per_vb = Psbt::DEFAULT_MAX_FEE_RATE.to_sat_per_vb_ceil(),
            "Refused a signed sweep: fee rate above the limit"
        ),
        ExtractTxError::MissingInputValue { .. } => warn!(
            %keyset_id,
            "Refused a signed sweep: an input has no value"
        ),
        ExtractTxError::SendingTooMuch { .. } => warn!(
            %keyset_id,
            "Refused a signed sweep: the outputs exceed the inputs"
        ),
        // `ExtractTxError` is non-exhaustive.
        _ => warn!(%keyset_id, "Refused a signed sweep: it cannot be extracted"),
    }

    false
}

/// One co-signed sweep returned by [`PreparedSweep::sign_one`]. It is not
/// broadcast.
pub struct SignedSweep {
    psbt: Psbt,
}

impl SignedSweep {
    /// The signed (and, for legacy sources, finalized) PSBT.
    pub fn psbt(&self) -> Psbt {
        self.psbt.clone()
    }
}

/// Resolve which [`SigningMethod`] applies for signing `signing_keyset_id`
/// on `full_account`. A request to sign the active keyset is mobile-pay;
/// any other keyset is a sweep into the active (destination) keyset.
/// Pure over already-fetched account state (no PSBT needed), so callers
/// can use it to classify the request before signing.
pub fn determine_signing_method(
    full_account: &FullAccount,
    signing_keyset_id: &KeysetId,
) -> Result<SigningMethod, SigningError> {
    let source_keyset = full_account
        .spending_keysets
        .get(signing_keyset_id)
        .ok_or_else(|| SigningError::NoSpendKeyset(signing_keyset_id.to_owned()))?;

    let is_mobile_pay = full_account.active_keyset_id == *signing_keyset_id;

    Ok(match source_keyset {
        SpendingKeyset::LegacyMultiSig(legacy_source) => {
            if is_mobile_pay {
                SigningMethod::LegacyMobilePay {
                    source_descriptor: legacy_source.clone().into(),
                }
            } else {
                let active_keyset = full_account
                    .active_spending_keyset()
                    .ok_or(SigningError::NoActiveSpendKeyset)?;

                match active_keyset {
                    SpendingKeyset::LegacyMultiSig(legacy_dest) => SigningMethod::LegacySweep {
                        source_descriptor: legacy_source.clone().into(),
                        active_descriptor: legacy_dest.clone().into(),
                    },
                    SpendingKeyset::PrivateMultiSig(private_dest) => {
                        SigningMethod::MigrationSweep {
                            source_descriptor: legacy_source.clone().into(),
                            active_keyset: private_dest.clone(),
                        }
                    }
                }
            }
        }
        SpendingKeyset::PrivateMultiSig(source_keyset) => {
            if is_mobile_pay {
                SigningMethod::PrivateMobilePay {
                    source_keyset: source_keyset.clone(),
                }
            } else {
                let active_keyset = full_account
                    .active_spending_keyset()
                    .ok_or(SigningError::NoActiveSpendKeyset)?
                    .private_multi_sig_or(SigningError::ConflictingKeysetType)?;

                SigningMethod::PrivateSweep {
                    source_keyset: source_keyset.clone(),
                    active_keyset: active_keyset.clone(),
                }
            }
        }
    })
}

pub struct SigningStrategyFactory {
    signing_processor: SigningProcessor<Initialized>,
    screener_service: Arc<ScreenerService>,
    exchange_rate_service: ExchangeRateService,
    daily_spend_record_service: DailySpendRecordService,
    signed_psbt_cache_service: SignedPsbtCacheService,
    feature_flags_service: FeatureFlagsService,
}

impl SigningStrategyFactory {
    pub fn new(
        signing_processor: SigningProcessor<Initialized>,
        screener_service: Arc<ScreenerService>,
        exchange_rate_service: ExchangeRateService,
        daily_spend_record_service: DailySpendRecordService,
        signed_psbt_cache_service: SignedPsbtCacheService,
        feature_flags_service: FeatureFlagsService,
    ) -> Self {
        Self {
            signing_processor,
            screener_service,
            exchange_rate_service,
            daily_spend_record_service,
            signed_psbt_cache_service,
            feature_flags_service,
        }
    }

    /// Build the signing strategy for a Mobile Pay spend from the active
    /// keyset. A sweep (any other keyset) returns
    /// [`SigningError::SweepRequiresPrepareSweep`]: sweeps go through
    /// [`crate::routes::prepare_sweep`], which runs the hardware-serial gate and
    /// never broadcasts.
    pub async fn construct_strategy(
        &self,
        full_account: &FullAccount,
        config: Config,
        signing_keyset_id: &KeysetId,
        unsigned_psbt: Psbt,
        grant: Option<TransactionVerificationGrantView>,
        rpc_uris: &ElectrumRpcUris,
        context_key: Option<ContextKey>,
    ) -> Result<Box<dyn SigningStrategy>, SigningError> {
        let signing_method = determine_signing_method(full_account, signing_keyset_id)?;

        if signing_method.is_sweep() {
            return Err(SigningError::SweepRequiresPrepareSweep);
        }

        let signing_strategy: Box<dyn SigningStrategy> = Self::create_mobile_pay_signing_strategy(
            full_account,
            &config,
            self.signing_processor.clone(),
            unsigned_psbt,
            signing_method,
            signing_keyset_id,
            grant,
            rpc_uris,
            &self.screener_service,
            &self.exchange_rate_service,
            &self.daily_spend_record_service,
            &self.signed_psbt_cache_service,
            &self.feature_flags_service,
            context_key,
        )
        .await?;

        Ok(signing_strategy)
    }

    async fn create_mobile_pay_signing_strategy(
        full_account: &FullAccount,
        config: &Config,
        signing_processor: SigningProcessor<Initialized>,
        unsigned_psbt: Psbt,
        signing_method: SigningMethod,
        keyset_id: &KeysetId,
        grant: Option<TransactionVerificationGrantView>,
        rpc_uris: &ElectrumRpcUris,
        screener_service: &Arc<ScreenerService>,
        exchange_rate_service: &ExchangeRateService,
        daily_spend_record_service: &DailySpendRecordService,
        signed_psbt_cache_service: &SignedPsbtCacheService,
        feature_flags_service: &FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> Result<Box<MobilePaySigningStrategy>, SigningError> {
        // Validate commitments before fetching/creating daily records, and
        // before WSM signing or success-cache lookup. Recovery sweeps never enter
        // this path. This is separate from later rules because their setup reads
        // and may create spending records.
        if let SigningMethod::PrivateMobilePay { source_keyset } = &signing_method {
            use crate::spend_rules::{change_commitment_rule::ChangeCommitmentRule, Rule};
            let enforced = crate::change_commitment::enforced(
                feature_flags_service,
                &full_account.id,
                config.change_commitment_enforcement,
            );
            ChangeCommitmentRule::new(source_keyset, enforced)
                .check_transaction(&unsigned_psbt)
                .map_err(|error| crate::spend_rules::errors::SpendRuleCheckErrors(vec![error]))?;
        }
        let limit = full_account
            .spending_limit
            .clone()
            .ok_or(SigningError::MissingMobilePaySettings)?;

        let network = full_account
            .active_spending_keyset()
            .ok_or(SigningError::NoActiveSpendKeyset)?
            .network();

        let daily_limit_sats = sats_for_limit(&limit, config, exchange_rate_service).await?;

        // The change cap applies to private keysets only.
        let change_cap_sats = match &signing_method {
            SigningMethod::PrivateMobilePay { .. } => {
                Self::create_change_cap_sats(
                    &full_account.id,
                    config,
                    exchange_rate_service,
                    feature_flags_service,
                )
                .await?
            }
            _ => None,
        };

        let features = Features {
            settings: Settings { limit },
            daily_limit_sats,
            change_cap_sats,
            require_fee_inclusive_history: require_fee_inclusive_history(
                feature_flags_service,
                &full_account.id,
            ),
        };

        let transaction_verification_features = Self::create_transaction_verification_features(
            &full_account.id,
            &full_account.transaction_verification_policy,
            grant,
            full_account.hardware_auth_pubkey,
            config,
            exchange_rate_service,
            feature_flags_service,
        )
        .await?;
        let mobile_pay_spending_record =
            get_mobile_pay_spending_record(&full_account.id, daily_spend_record_service).await?;

        Ok(Box::new(MobilePaySigningStrategy::new(
            &full_account.clone().into(),
            signing_processor,
            unsigned_psbt,
            signing_method,
            keyset_id.to_owned(),
            rpc_uris,
            network.into(),
            &features,
            mobile_pay_spending_record,
            screener_service.clone(),
            signed_psbt_cache_service.clone(),
            daily_spend_record_service.clone(),
            feature_flags_service.clone(),
            transaction_verification_features,
            context_key,
        )?))
    }

    /// Resolve the daily change cap for a private (chaincode-delegation)
    /// keyset. `None` disables the rule.
    async fn create_change_cap_sats(
        account_id: &AccountId,
        config: &Config,
        exchange_rate_service: &ExchangeRateService,
        feature_flags_service: &FeatureFlagsService,
    ) -> Result<Option<u64>, SigningError> {
        let Some(cap_usd) = Self::resolve_change_cap_usd(feature_flags_service, account_id) else {
            return Ok(None);
        };

        // `as` saturates, so an absurd flag value clamps rather than wraps.
        let cap = Money {
            amount: (cap_usd * 100.0).round() as u64, // cents
            currency_code: CurrencyCode::USD,
        };
        Ok(Some(
            sats_for_threshold(&cap, config, exchange_rate_service).await?,
        ))
    }

    /// Daily change cap in whole USD, or `None` when
    /// [`MOBILE_PAY_CHANGE_CAP_ENABLED`] is explicitly `false`. Any evaluation
    /// failure on either flag falls back to enforcing [`DEFAULT_CHANGE_CAP_USD`].
    fn resolve_change_cap_usd(
        feature_flags_service: &FeatureFlagsService,
        account_id: &AccountId,
    ) -> Option<f64> {
        let context_key = account_context_key(account_id);

        let enabled = evaluate_flag_value::<bool>(
            feature_flags_service,
            MOBILE_PAY_CHANGE_CAP_ENABLED.key,
            &context_key,
        )
        .unwrap_or_else(|e| {
            error!(
                "Failed to evaluate {}: {e}; enforcing default change cap",
                MOBILE_PAY_CHANGE_CAP_ENABLED.key
            );
            true
        });
        if !enabled {
            return None;
        }

        let cap_usd = match evaluate_flag_value::<f64>(
            feature_flags_service,
            MOBILE_PAY_CHANGE_CAP_USD.key,
            &context_key,
        ) {
            Ok(usd) if usd.is_finite() && usd > 0.0 => usd,
            Ok(_) => {
                error!(
                    "{} is not a positive finite number; using default",
                    MOBILE_PAY_CHANGE_CAP_USD.key
                );
                DEFAULT_CHANGE_CAP_USD
            }
            Err(e) => {
                error!(
                    "Failed to evaluate {}: {e}; using default",
                    MOBILE_PAY_CHANGE_CAP_USD.key
                );
                DEFAULT_CHANGE_CAP_USD
            }
        };
        Some(cap_usd)
    }

    /// `None` means "no verification is required of this spend", which is what
    /// the rule below treats as a pass.
    ///
    /// The kill switch is checked first: with the feature off, the routes that
    /// would let a customer satisfy a policy are closed, so continuing to
    /// enforce a stored policy would strand the account behind an approval
    /// path it cannot complete. Resolved against the same bare account-keyed
    /// context the routes use, so both halves agree per account.
    async fn create_transaction_verification_features(
        account_id: &AccountId,
        policy: &Option<TransactionVerificationPolicy>,
        grant: Option<TransactionVerificationGrantView>,
        expected_hw_auth_public_key: PublicKey,
        config: &Config,
        exchange_rate_service: &ExchangeRateService,
        feature_flags_service: &FeatureFlagsService,
    ) -> Result<Option<TransactionVerificationFeatures>, SigningError> {
        if !transaction_verification_enabled(
            feature_flags_service,
            &account_context_key(account_id),
        ) {
            return Ok(None);
        }

        match policy {
            Some(TransactionVerificationPolicy::Threshold(amount)) => {
                Ok(Some(TransactionVerificationFeatures {
                    policy: TransactionVerificationPolicy::Threshold(*amount),
                    verification_sats: sats_for_threshold(amount, config, exchange_rate_service)
                        .await?,
                    grant,
                    wik_pub_key: config.wik_pub_key,
                    expected_hw_auth_public_key,
                }))
            }
            Some(TransactionVerificationPolicy::Always) => {
                Ok(Some(TransactionVerificationFeatures {
                    policy: TransactionVerificationPolicy::Always,
                    verification_sats: 0,
                    grant,
                    wik_pub_key: config.wik_pub_key,
                    expected_hw_auth_public_key,
                }))
            }
            Some(TransactionVerificationPolicy::Never) | None => Ok(None),
        }
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use feature_flags::config::Config as FeatureFlagsConfig;
    use rstest::rstest;
    use types::account::identifiers::AccountId;

    use super::{sweep_is_extractable, SigningStrategyFactory};
    use crate::error::SigningError;
    use crate::{DEFAULT_CHANGE_CAP_USD, MOBILE_PAY_CHANGE_CAP_ENABLED, MOBILE_PAY_CHANGE_CAP_USD};
    use bdk_utils::bdk::bitcoin::{
        absolute::LockTime, psbt::Psbt, transaction::Version, Amount, OutPoint, ScriptBuf,
        Sequence, Transaction, TxIn, TxOut, Witness,
    };
    use types::account::identifiers::KeysetId;

    async fn resolve_with_flags(flags: &[(&str, &str)]) -> Option<f64> {
        let overrides = flags
            .iter()
            .map(|(k, v)| (k.to_string(), v.to_string()))
            .collect::<HashMap<_, _>>();
        let feature_flags_service = FeatureFlagsConfig::new_with_overrides(overrides)
            .to_service()
            .await
            .unwrap();
        SigningStrategyFactory::resolve_change_cap_usd(
            &feature_flags_service,
            &AccountId::gen().unwrap(),
        )
    }

    #[tokio::test]
    async fn explicit_false_disables_the_cap() {
        assert_eq!(
            resolve_with_flags(&[(MOBILE_PAY_CHANGE_CAP_ENABLED.key, "false")]).await,
            None
        );
    }

    #[tokio::test]
    async fn missing_flags_enforce_the_default_cap() {
        assert_eq!(resolve_with_flags(&[]).await, Some(DEFAULT_CHANGE_CAP_USD));
    }

    #[tokio::test]
    async fn configured_usd_value_is_used() {
        assert_eq!(
            resolve_with_flags(&[
                (MOBILE_PAY_CHANGE_CAP_ENABLED.key, "true"),
                (MOBILE_PAY_CHANGE_CAP_USD.key, "250000"),
            ])
            .await,
            Some(250_000.0)
        );
    }

    #[rstest]
    #[case::missing(None)]
    #[case::zero(Some("0"))]
    #[case::negative(Some("-1"))]
    #[case::nan(Some("NaN"))]
    #[case::infinite(Some("inf"))]
    #[case::non_numeric(Some("abc"))]
    #[tokio::test]
    async fn unusable_usd_values_enforce_the_default_cap(#[case] usd: Option<&str>) {
        let mut flags = vec![(MOBILE_PAY_CHANGE_CAP_ENABLED.key, "true")];
        if let Some(usd) = usd {
            flags.push((MOBILE_PAY_CHANGE_CAP_USD.key, usd));
        }
        assert_eq!(
            resolve_with_flags(&flags).await,
            Some(DEFAULT_CHANGE_CAP_USD)
        );
    }

    #[tokio::test]
    async fn unparseable_enabled_flag_enforces_the_default_cap() {
        assert_eq!(
            resolve_with_flags(&[(MOBILE_PAY_CHANGE_CAP_ENABLED.key, "abc")]).await,
            Some(DEFAULT_CHANGE_CAP_USD)
        );
    }

    /// A finalized one-input, one-output PSBT whose input is worth
    /// `input_sats` and whose output is worth `output_sats`.
    fn finalized_psbt(input_sats: u64, output_sats: u64, with_input_value: bool) -> Psbt {
        let script = ScriptBuf::new_op_return([1u8]);
        let unsigned_tx = Transaction {
            version: Version::TWO,
            lock_time: LockTime::ZERO,
            input: vec![TxIn {
                previous_output: OutPoint::null(),
                script_sig: ScriptBuf::new(),
                sequence: Sequence::MAX,
                witness: Witness::new(),
            }],
            output: vec![TxOut {
                value: Amount::from_sat(output_sats),
                script_pubkey: script.clone(),
            }],
        };
        let mut psbt = Psbt::from_unsigned_tx(unsigned_tx).unwrap();
        if with_input_value {
            psbt.inputs[0].witness_utxo = Some(TxOut {
                value: Amount::from_sat(input_sats),
                script_pubkey: script,
            });
        }
        psbt.inputs[0].final_script_witness =
            Some(Witness::from_slice(&[vec![7u8; 72], vec![8u8; 33]]));
        psbt
    }

    fn weight_wu() -> u64 {
        finalized_psbt(1_000_000, 1_000, true)
            .extract_tx_unchecked_fee_rate()
            .weight()
            .to_wu()
    }

    fn extractable(psbt: &Psbt) -> bool {
        sweep_is_extractable(psbt, &KeysetId::gen().unwrap())
    }

    #[test]
    fn a_sweep_at_the_fee_rate_limit_is_extractable() {
        // 25,000 sat/vB is 6,250,000 sat/kwu, so the fee is 6,250 sat per
        // weight unit. A fee rate equal to the limit is allowed.
        let fee = 6_250 * weight_wu();
        let input = fee + 10_000;
        assert!(extractable(&finalized_psbt(input, input - fee, true)));
    }

    #[test]
    fn a_sweep_above_the_fee_rate_limit_is_not_extractable() {
        let fee = 6_250 * weight_wu() + 1;
        let input = fee + 10_000;
        assert!(!extractable(&finalized_psbt(input, input - fee, true)));
    }

    #[test]
    fn a_sweep_with_outputs_above_inputs_is_not_extractable() {
        assert!(!extractable(&finalized_psbt(10_000, 10_001, true)));
    }

    #[test]
    fn a_sweep_with_a_missing_input_value_is_not_extractable() {
        assert!(!extractable(&finalized_psbt(10_000, 9_000, false)));
    }

    #[test]
    fn the_extractable_check_leaves_the_psbt_unchanged() {
        let psbt = finalized_psbt(10_000, 9_000, true);
        let before = psbt.clone();
        assert!(extractable(&psbt));
        assert_eq!(psbt, before);
    }

    #[test]
    fn sweep_errors_name_no_transaction_and_map_to_500() {
        use errors::ApiError;
        for error in [
            SigningError::SweepNotExtractable,
            SigningError::SweepRequiresPrepareSweep,
        ] {
            assert!(matches!(
                ApiError::from(error),
                ApiError::GenericInternalApplicationError(_)
            ));
        }
        assert_eq!(
            SigningError::SweepNotExtractable.to_string(),
            "The signed sweep transaction cannot be extracted from the PSBT"
        );
        assert!(SigningError::SweepRequiresPrepareSweep
            .to_string()
            .contains("prepare_sweep"));
    }
}
