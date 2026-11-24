use crate::spend_rules::errors::SpendRuleCheckError;
use bdk_utils::bdk::bitcoin::psbt::Psbt;
use bdk_utils::bdk::bitcoin::secp256k1::PublicKey;
use bdk_utils::{get_wallet_debit_for_psbt, AttributableWallet, WalletDebit};
use serde::{Deserialize, Serialize};
use types::{
    account::{entities::TransactionVerificationPolicy, spend_limit::SpendingLimit},
    transaction_verification::router::TransactionVerificationGrantView,
};
use utoipa::ToSchema;

/// Wallet amounts computed once for an immutable PSBT. Policy checks may still reject it.
/// Keep calculation failures so independent rules retain their normal error handling.
#[derive(Clone)]
pub struct MobilePayTransaction<'a> {
    psbt: &'a Psbt,
    debit: Result<WalletDebit, SpendRuleCheckError>,
}

impl<'a> MobilePayTransaction<'a> {
    pub fn new(wallet: &dyn AttributableWallet, psbt: &'a Psbt) -> Self {
        let debit = get_wallet_debit_for_psbt(wallet, psbt).map_err(|error| match error {
            bdk_utils::error::BdkUtilError::PsbtInputDoesNotBelongToWallet => {
                SpendRuleCheckError::PsbtInputsDontBelongToOriginWallet
            }
            _ => SpendRuleCheckError::CouldNotFetchSpendAmount(error.to_string()),
        });
        Self { psbt, debit }
    }

    pub fn psbt(&self) -> &'a Psbt {
        self.psbt
    }

    pub fn debit(&self) -> Result<&WalletDebit, SpendRuleCheckError> {
        self.debit.as_ref().map_err(Clone::clone)
    }
}

#[derive(Debug, Default)]
pub struct Features {
    pub settings: Settings,
    pub daily_limit_sats: u64,
    /// Reject fee-exclusive history after the recording rollout has drained.
    pub require_fee_inclusive_history: bool,
    /// Cap on the total value a day's transactions may classify as change back
    /// to the wallet. `None` disables the check. Only set for private
    /// (chaincode-delegation) keysets.
    pub change_cap_sats: Option<u64>,
}

#[derive(Clone, Debug, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
#[derive(Default)]
pub struct Settings {
    pub limit: SpendingLimit,
}

#[derive(Debug)]
pub struct TransactionVerificationFeatures {
    pub policy: TransactionVerificationPolicy,
    pub verification_sats: u64,
    pub grant: Option<TransactionVerificationGrantView>,
    pub wik_pub_key: PublicKey,
    pub expected_hw_auth_public_key: PublicKey,
}
