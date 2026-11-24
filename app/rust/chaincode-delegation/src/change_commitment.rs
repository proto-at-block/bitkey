//! App-side BKCC1 tree cache and final PSBT proof attachment.
//!
//! This cache is disposable computation, not allocation or recovery state. Callers supply
//! the authoritative active registration on every attachment, after final PSBT construction.

use std::sync::Mutex;

use bitcoin::{
    bip32::{ChildNumber, Xpub},
    key::Secp256k1,
    psbt::{raw::ProprietaryKey, Psbt},
    script::Builder,
    secp256k1::{PublicKey, Scalar},
    ScriptBuf,
};
use crypto::chaincode_delegation::{
    change_commitment::{ChangeCommitmentTree, ChangeRange, ChangeTweakDerivation, TweakTriple},
    HwAccountLevelDescriptorPublicKeys, Keyset, XpubWithOrigin,
};
use miniscript::DescriptorPublicKey;
use thiserror::Error;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ChangeCommitmentKeyset {
    pub keyset_id: String,
    pub app_account_dpub: DescriptorPublicKey,
    pub server_root_xpub: Xpub,
    pub hw_dpub: DescriptorPublicKey,
}

/// `max_window` is a native resource budget; app adapters pass their fixed supported bound.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ChangeCommitmentWindow {
    pub range_start: u32,
    pub range_end: u32,
    pub leaf_version: u8,
    pub max_window: u32,
}

#[derive(Clone, Debug)]
pub struct ChangeCommitmentState {
    pub root: String,
    pub window: ChangeCommitmentWindow,
}

#[derive(Debug, Error, PartialEq, Eq)]
pub enum AppChangeCommitmentError {
    #[error("Invalid change commitment state: {reason}")]
    InvalidState { reason: String },
    #[error("Change index {index} is outside [{range_start}, {range_end})")]
    OutOfWindow {
        index: u32,
        range_start: u32,
        range_end: u32,
    },
    #[error("Locally generated commitment differs from the registered root")]
    RootMismatch,
    #[error("Invalid change output: {reason}")]
    InvalidOutput { reason: String },
    #[error("Unable to derive change commitment: {reason}")]
    Derivation { reason: String },
}

type Result<T> = std::result::Result<T, AppChangeCommitmentError>;

struct CachedTree {
    keyset: ChangeCommitmentKeyset,
    window: ChangeCommitmentWindow,
    derivation: ChangeTweakDerivation,
    tree: ChangeCommitmentTree,
}

/// Retains at most one tree, keyed by keyset identity AND derivation material, range and version.
/// A new registration replaces the cached entry. Cache loss deterministically rebuilds it.
#[derive(Default)]
pub struct ChangeCommitmentCache {
    entry: Mutex<Option<CachedTree>>,
}

impl ChangeCommitmentCache {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn clear(&self) {
        *self.entry.lock().unwrap_or_else(|error| error.into_inner()) = None;
    }

    /// Computes the app root for registration or comparison with a W3-authored root.
    pub fn root(
        &self,
        keyset: ChangeCommitmentKeyset,
        window: ChangeCommitmentWindow,
    ) -> Result<String> {
        self.with_tree(keyset, window, |cached| {
            Ok(hex(&cached.tree.commitment().root()))
        })
    }

    /// Validate every actual final change output before selecting replacement coverage.
    /// This inspects the PSBT; it neither allocates addresses nor needs a registered tree.
    pub fn change_indices(&self, psbt: Psbt, keyset: ChangeCommitmentKeyset) -> Result<Vec<u32>> {
        let keyset = keyset.as_keyset()?;
        let derivation = ChangeTweakDerivation::new(&Secp256k1::new(), &keyset)
            .map_err(derivation_error)?;
        let bases = [
            keyset.app_account_xpub_with_origin.xpub.public_key,
            keyset.hw_descriptor_public_keys.account_xpub().public_key,
            keyset.server_root_xpub.public_key,
        ];
        if psbt.outputs.len() != psbt.unsigned_tx.output.len() {
            return Err(invalid_output("PSBT output count differs from transaction"));
        }
        let mut indices = Vec::new();
        for (output, txout) in psbt.outputs.iter().zip(&psbt.unsigned_tx.output) {
            let Some(index) = change_index(output, &keyset)? else {
                if let Some(actual_witness) = &output.witness_script {
                    let tweaks = final_tweaks(output, &bases)?;
                    let witness = witness_script(tweaked_keys(&bases, tweaks)?);
                    if actual_witness == &witness && txout.script_pubkey == witness.to_p2wsh() {
                        return Err(invalid_output("Wallet output is missing a valid change derivation index"));
                    }
                }
                continue;
            };
            let tweaks = final_tweaks(output, &bases)?;
            if tweaks != derivation.tweaks(index).map_err(derivation_error)? {
                return Err(invalid_output("Final tweaks do not match the change index"));
            }
            let keys = tweaked_keys(&bases, tweaks)?;
            if keys.iter().any(|key| !output.bip32_derivation.contains_key(key)) {
                return Err(invalid_output("Tweaks do not match output derivation keys"));
            }
            let witness = witness_script(keys);
            if output.witness_script.as_ref() != Some(&witness)
                || txout.script_pubkey != witness.to_p2wsh()
            {
                return Err(invalid_output("Final output script does not match its tweaks"));
            }
            indices.push(index);
        }
        Ok(indices)
    }

    /// Always removes previous subtype-1 fields, then checks and proves the exact final subtype-0
    /// bytes. Every call rechecks the authoritative root, output derivations and actual scripts.
    pub fn psbt_with_proofs(
        &self,
        psbt: Psbt,
        keyset: ChangeCommitmentKeyset,
        state: ChangeCommitmentState,
    ) -> Result<Psbt> {
        let mut psbt = without_change_proofs(psbt);
        self.with_tree(keyset, state.window, |cached| {
            if hex(&cached.tree.commitment().root()) != state.root {
                return Err(AppChangeCommitmentError::RootMismatch);
            }
            let keyset = cached.keyset.as_keyset()?;
            let bases = [
                keyset.app_account_xpub_with_origin.xpub.public_key,
                keyset.hw_descriptor_public_keys.account_xpub().public_key,
                keyset.server_root_xpub.public_key,
            ];
            if psbt.outputs.len() != psbt.unsigned_tx.output.len() {
                return Err(invalid_output("PSBT output count differs from transaction"));
            }
            for (output, txout) in psbt.outputs.iter_mut().zip(&psbt.unsigned_tx.output) {
                let Some(index) = change_index(output, &keyset)? else {
                    // The server classifies change by the final tweaks and scripts, not optional
                    // derivation metadata. Never silently drop a wallet output's required proof.
                    if let Some(actual_witness) = &output.witness_script {
                        // With a witness script, the server requires reconstructable tweaks even
                        // when the reconstructed script differs and the output remains outflow.
                        let tweaks = final_tweaks(output, &bases)?;
                        let witness = witness_script(tweaked_keys(&bases, tweaks)?);
                        if actual_witness == &witness && txout.script_pubkey == witness.to_p2wsh() {
                            return Err(invalid_output(
                                "Wallet output is missing a valid change derivation index",
                            ));
                        }
                    }
                    continue;
                };
                let range = cached.tree.commitment().range();
                if !(range.start()..range.end()).contains(&index) {
                    return Err(AppChangeCommitmentError::OutOfWindow {
                        index,
                        range_start: range.start(),
                        range_end: range.end(),
                    });
                }
                let tweaks = final_tweaks(output, &bases)?;
                let proof = cached.tree.proof(index).map_err(derivation_error)?;
                // Do not prove freshly recomputed values while serializing a different final triple.
                cached
                    .tree
                    .commitment()
                    .verify(&cached.derivation.context(), &tweaks, &proof)
                    .map_err(|_| invalid_output("Final tweaks do not match the committed index"))?;
                let keys = tweaked_keys(&bases, tweaks)?;
                if keys
                    .iter()
                    .any(|key| !output.bip32_derivation.contains_key(key))
                {
                    return Err(invalid_output("Tweaks do not match output derivation keys"));
                }
                let witness = witness_script(keys);
                if output.witness_script.as_ref() != Some(&witness)
                    || txout.script_pubkey != witness.to_p2wsh()
                {
                    return Err(invalid_output(
                        "Final output script does not match its tweaks",
                    ));
                }
                output.proprietary.insert(proof_key(), proof.encode());
            }
            Ok(psbt)
        })
    }

    fn with_tree<T>(
        &self,
        keyset: ChangeCommitmentKeyset,
        window: ChangeCommitmentWindow,
        action: impl FnOnce(&CachedTree) -> Result<T>,
    ) -> Result<T> {
        let mut entry = self.entry.lock().unwrap_or_else(|error| error.into_inner());
        let result = (|| {
            let count = window
                .range_end
                .checked_sub(window.range_start)
                .ok_or_else(|| invalid_state("Range end precedes start"))?;
            let range = ChangeRange::new(window.range_start, count, window.max_window)
                .map_err(|error| invalid_state(&error.to_string()))?;
            if window.leaf_version != 1 {
                return Err(invalid_state("Unsupported leaf version"));
            }
            if !entry
                .as_ref()
                .is_some_and(|cached| cached.keyset == keyset && cached.window == window)
            {
                // Drop the stale tree before allocating its replacement.
                *entry = None;
                let derivation =
                    ChangeTweakDerivation::new(&Secp256k1::new(), &keyset.as_keyset()?)
                        .map_err(derivation_error)?;
                let tree = ChangeCommitmentTree::new(&derivation, range, window.leaf_version)
                    .map_err(derivation_error)?;
                *entry = Some(CachedTree {
                    keyset,
                    window,
                    derivation,
                    tree,
                });
            }
            action(entry.as_ref().expect("Tree initialized above"))
        })();
        // Never retain stale or failed registration state as an apparently usable cache entry.
        if result.is_err() {
            *entry = None;
        }
        result
    }
}

impl ChangeCommitmentKeyset {
    fn as_keyset(&self) -> Result<Keyset> {
        fn account(dpub: &DescriptorPublicKey) -> Result<(bitcoin::bip32::Fingerprint, Xpub)> {
            match dpub {
                DescriptorPublicKey::XPub(key) if key.xkey.depth == 3 => {
                    let origin = key
                        .origin
                        .as_ref()
                        .ok_or_else(|| invalid_state("Missing account origin"))?;
                    Ok((origin.0, key.xkey))
                }
                _ => Err(invalid_state(
                    "Expected an account-depth descriptor public key",
                )),
            }
        }
        if self.keyset_id.is_empty() || self.server_root_xpub.depth != 0 {
            return Err(invalid_state("Missing keyset ID or non-root server key"));
        }
        let (app_fingerprint, app) = account(&self.app_account_dpub)?;
        let (hw_fingerprint, hardware) = account(&self.hw_dpub)?;
        if app.network != hardware.network || app.network != self.server_root_xpub.network {
            return Err(invalid_state("Keyset networks differ"));
        }
        Ok(Keyset {
            app_account_xpub_with_origin: XpubWithOrigin {
                fingerprint: app_fingerprint,
                xpub: app,
            },
            hw_descriptor_public_keys: HwAccountLevelDescriptorPublicKeys::new(
                hw_fingerprint,
                hardware,
            ),
            server_root_xpub: self.server_root_xpub,
        })
    }
}

fn change_index(output: &bitcoin::psbt::Output, keyset: &Keyset) -> Result<Option<u32>> {
    let fingerprints = [
        keyset.app_account_xpub_with_origin.fingerprint,
        keyset.hw_descriptor_public_keys.root_fingerprint(),
        keyset.server_root_xpub.fingerprint(),
    ];
    let mut index = None;
    let mut change_keys = 0;
    let mut non_change_keys = 0;
    for (fingerprint, path) in output.bip32_derivation.values() {
        if !fingerprints.contains(fingerprint) {
            continue;
        }
        let path = path.as_ref();
        let [.., ChildNumber::Normal { index: branch }, ChildNumber::Normal { index: child }] =
            path
        else {
            return Err(invalid_output("Missing or hardened output branch/index"));
        };
        if *branch != 1 {
            non_change_keys += 1;
            continue;
        }
        if index.is_some_and(|index| index != *child) {
            return Err(invalid_output("Output keys disagree on change index"));
        }
        index = Some(*child);
        change_keys += 1;
    }
    if index.is_some()
        && (change_keys != 3 || non_change_keys != 0 || output.bip32_derivation.len() != 3)
    {
        return Err(invalid_output(
            "Change output must identify all three role keys",
        ));
    }
    Ok(index)
}

fn final_tweaks(output: &bitcoin::psbt::Output, bases: &[PublicKey; 3]) -> Result<TweakTriple> {
    let mut tweaks = [Scalar::ZERO; 3];
    for (slot, base) in tweaks.iter_mut().zip(bases) {
        let key = ProprietaryKey {
            prefix: b"CCDT".to_vec(),
            subtype: 0,
            key: base.serialize().to_vec(),
        };
        let bytes = output
            .proprietary
            .get(&key)
            .ok_or_else(|| invalid_output("Missing final subtype-0 tweak"))?;
        *slot = Scalar::from_be_bytes(
            bytes
                .as_slice()
                .try_into()
                .map_err(|_| invalid_output("Invalid tweak length"))?,
        )
        .map_err(|_| invalid_output("Invalid tweak scalar"))?;
    }
    Ok(tweaks)
}

fn tweaked_keys(bases: &[PublicKey; 3], tweaks: TweakTriple) -> Result<Vec<PublicKey>> {
    let secp = Secp256k1::new();
    bases
        .iter()
        .zip(tweaks)
        .map(|(base, tweak)| {
            base.add_exp_tweak(&secp, &tweak)
                .map_err(|_| invalid_output("Invalid tweaked public key"))
        })
        .collect()
}

fn witness_script(mut keys: Vec<PublicKey>) -> ScriptBuf {
    keys.sort_by_key(PublicKey::serialize);
    let mut builder = Builder::new().push_int(2);
    for key in keys {
        builder = builder.push_slice(key.serialize());
    }
    builder
        .push_int(3)
        .push_opcode(bitcoin::opcodes::all::OP_CHECKMULTISIG)
        .into_script()
}

fn proof_key() -> ProprietaryKey {
    ProprietaryKey {
        prefix: b"CCDT".to_vec(),
        subtype: 1,
        key: vec![],
    }
}

/// Every tweak/reconstruction path invalidates proofs, including sweep and fee-bump reuse.
pub(crate) fn without_change_proofs(mut psbt: Psbt) -> Psbt {
    for output in &mut psbt.outputs {
        output
            .proprietary
            .retain(|key, _| key.prefix != b"CCDT" || key.subtype != 1);
    }
    psbt
}

fn invalid_state(reason: &str) -> AppChangeCommitmentError {
    AppChangeCommitmentError::InvalidState {
        reason: reason.into(),
    }
}
fn invalid_output(reason: &str) -> AppChangeCommitmentError {
    AppChangeCommitmentError::InvalidOutput {
        reason: reason.into(),
    }
}
fn derivation_error(error: impl std::fmt::Display) -> AppChangeCommitmentError {
    AppChangeCommitmentError::Derivation {
        reason: error.to_string(),
    }
}
fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|byte| format!("{byte:02x}")).collect()
}

#[cfg(test)]
mod tests;
