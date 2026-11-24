use super::{errors::SpendRuleCheckError, Rule};
use crate::{change_commitment::require_commitment, metrics};
use bdk_utils::{
    bdk::bitcoin::psbt::{raw::ProprietaryKey, Psbt},
    ChaincodeDelegationCollaboratorWallet,
};
use crypto::chaincode_delegation::{
    change_commitment::{keyset_context, ChangeCommitment, ChangeProof, ChangeRange},
    common::{PROPRIETARY_KEY_PREFIX, PROPRIETARY_KEY_SUBTYPE_CHANGE_PROOF},
};
use types::account::spending::{PrivateMultiSigSpendingKeyset, MAX_CHANGE_INDEX};

/// Runs before any signing or spending-record/cache side effect. The rollout
/// decision has already been resolved using the account, independently of M.
pub(crate) struct ChangeCommitmentRule<'a> {
    keyset: &'a PrivateMultiSigSpendingKeyset,
    enforced: bool,
}
impl<'a> ChangeCommitmentRule<'a> {
    pub fn new(keyset: &'a PrivateMultiSigSpendingKeyset, enforced: bool) -> Self {
        Self { keyset, enforced }
    }
}
impl Rule for ChangeCommitmentRule<'_> {
    fn check_transaction(&self, psbt: &Psbt) -> Result<(), SpendRuleCheckError> {
        if !self.enforced {
            return Ok(());
        }
        // Even a no-change transaction requires enrollment.
        require_commitment(self.keyset)?;
        let stored = self
            .keyset
            .change_commitment
            .as_ref()
            .expect("checked above");
        let invalid = || {
            metrics::CHANGE_PROOF_INVALID.add(1, &[]);
            SpendRuleCheckError::ChangeProofInvalid {
                range_start: stored.range_start,
                range_end: stored.range_end,
            }
        };
        let count = stored
            .range_end
            .checked_sub(stored.range_start)
            .ok_or_else(invalid)?;
        // Verification folds at most 31 proof siblings; it never allocates or
        // computes the registered tree. Only the protocol domain bounds count.
        let range = ChangeRange::new(stored.range_start, count, 1 << 31).map_err(|_| invalid())?;
        let root = hex::decode(&stored.root)
            .ok()
            .and_then(|v| v.try_into().ok())
            .ok_or_else(invalid)?;
        let commitment =
            ChangeCommitment::new(root, range, stored.leaf_version).map_err(|_| invalid())?;
        let context = keyset_context(&[
            self.keyset.app_pub,
            self.keyset.hardware_pub,
            self.keyset.server_pub,
        ]);
        let wallet = ChaincodeDelegationCollaboratorWallet::new(
            self.keyset.server_pub,
            self.keyset.app_pub,
            self.keyset.hardware_pub,
        );
        let proof_key = ProprietaryKey {
            prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
            subtype: PROPRIETARY_KEY_SUBTYPE_CHANGE_PROOF,
            key: vec![],
        };
        for index in 0..psbt.unsigned_tx.output.len() {
            // Shared with outflow/change-cap calculation. Script mismatch stays
            // outflow, and malformed descriptor data remains a descriptor error.
            let Some(tweaks) = wallet
                .change_output_tweaks(psbt, index)
                .map_err(|e| SpendRuleCheckError::CouldNotFetchSpendAmount(e.to_string()))?
            else {
                continue;
            };
            let output = &psbt.outputs[index];
            let proof_bytes = output.proprietary.get(&proof_key).ok_or_else(invalid)?;
            // A single canonical subtype-1 entry covers the complete triple.
            if output
                .proprietary
                .keys()
                .filter(|key| {
                    key.prefix == PROPRIETARY_KEY_PREFIX
                        && key.subtype == PROPRIETARY_KEY_SUBTYPE_CHANGE_PROOF
                })
                .count()
                != 1
            {
                return Err(invalid());
            }
            let proof = ChangeProof::decode(proof_bytes).map_err(|_| invalid())?;
            let authenticated_index = commitment
                .verify(&context, &tweaks, &proof)
                .map_err(|_| invalid())?;
            if authenticated_index > MAX_CHANGE_INDEX {
                metrics::CHANGE_INDEX_LIMIT_EXCEEDED.add(1, &[]);
                return Err(SpendRuleCheckError::ChangeIndexLimitExceeded {
                    max_change_index: MAX_CHANGE_INDEX,
                });
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests;
