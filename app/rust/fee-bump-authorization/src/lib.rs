//! Verifies a Speed Up replacement before the wallet signs it.
//!
//! Speed Up only signs a replacement for an original this wallet signed. A replacement keeps the
//! original's payments, so the wallet checks the original's authorization from evidence it can
//! verify itself: the original's raw bytes, the raw bytes of its parents, and the wallet's
//! descriptors. It keeps no state.
//!
//! The replacement is approved only if the original's bytes hash to the expected txid, the
//! replacement spends every input of the original, and every original input:
//! - spends an output of a supplied parent, which is looked up by the txid its bytes hash to;
//! - spends a script one of the wallet's descriptors derives at a derivation index the
//!   replacement's PSBT gives for that input, trying each distinct index, normally one; the
//!   indices only say where to look, so a wrong one fails the check;
//! - carries its descriptor's threshold of valid signatures, each committing to the whole
//!   transaction with `SIGHASH_ALL`.
//!
//! This proves only that the wallet authorized the original. The replacement's outputs and fee
//! are trusted to be what BDK built.

mod original;
mod wallet;

use std::str::FromStr;

use bitcoin::psbt::Psbt;
use bitcoin::{Network, Txid};

pub struct FeeBumpRequest {
    /// The txid the wallet has on record for the original, in display (reversed hex) order.
    pub original_txid: String,
    /// The original transaction, consensus-serialized with witnesses.
    pub original_tx: Vec<u8>,
    /// Consensus-serialized transactions whose outputs the original spends, in any order.
    pub parent_txs: Vec<Vec<u8>>,
    /// The wallet's `wsh(sortedmulti(...))` descriptors, each with one unhardened wildcard, such
    /// as its receive and change descriptors. Private keys in them are only used to derive public
    /// keys.
    pub descriptors: Vec<String>,
    pub network: Network,
    /// The unsigned replacement, with the BIP32 derivation of each wallet input.
    pub replacement: Psbt,
}

#[derive(Debug, PartialEq, Eq)]
pub enum FeeBumpVerdict {
    Approved,
    /// The bytes supplied for the original are not a transaction the wallet authorized.
    OriginalUnauthorized {
        reason: UnauthorizedReason,
        detail: String,
    },
    /// A parent the original spends from was not supplied or could not be decoded.
    MissingData { detail: String },
    /// The original exceeds the standard transaction size, a parent exceeds the block size, or
    /// more parents were supplied than the original has inputs.
    LimitExceeded { detail: String },
    /// The replacement does not spend every input of the original.
    ReplacementRejected { detail: String },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UnauthorizedReason {
    MalformedTransaction,
    TxidMismatch,
    DuplicateInput,
    /// An input spends an output index its parent does not have.
    InvalidOutpoint,
    /// An input spends a script no wallet descriptor derives at the input's PSBT derivation.
    NotWalletInput,
    NonEmptyScriptSig,
    UnexpectedWitnessShape,
    NonDefaultSighash,
    InvalidSignature,
}

#[derive(Debug, thiserror::Error)]
pub enum FeeBumpVerificationError {
    #[error("Invalid descriptor: {reason}")]
    InvalidDescriptor { reason: String },
    #[error("Invalid request: {reason}")]
    InvalidRequest { reason: String },
}

pub fn verify_fee_bump(request: FeeBumpRequest) -> Result<FeeBumpVerdict, FeeBumpVerificationError> {
    let wallet = wallet::Wallet::new(&request.descriptors, request.network)?;
    let original_txid = Txid::from_str(&request.original_txid)
        .map_err(|e| invalid_request(&format!("original_txid: {e}")))?;
    Ok(original::verify(&request, &wallet, original_txid)
        .err()
        .unwrap_or(FeeBumpVerdict::Approved))
}

fn invalid_request(reason: &str) -> FeeBumpVerificationError {
    FeeBumpVerificationError::InvalidRequest {
        reason: reason.to_string(),
    }
}
