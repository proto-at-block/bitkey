//! Checks that the wallet authorized the original transaction the replacement replaces.

use std::collections::{HashMap, HashSet};

use bitcoin::hashes::Hash;
use bitcoin::secp256k1::{Message, Secp256k1, VerifyOnly};
use bitcoin::sighash::SighashCache;
use bitcoin::{consensus, psbt, OutPoint, Transaction, TxOut, Txid, Weight};
use miniscript::interpreter::{Interpreter, KeySigPair, SatisfiedConstraint};

use crate::wallet::{Owner, Wallet};
use crate::{FeeBumpRequest, FeeBumpVerdict, UnauthorizedReason};

const SIGHASH_ALL: u8 = 0x01;
/// Bitcoin Core's `MAX_STANDARD_TX_WEIGHT`. Any original a node relays is within it, and it
/// bounds the original to about 2,400 inputs. The byte limit applies before decoding.
const MAX_ORIGINAL_WEIGHT: Weight = Weight::from_wu(400_000);
const MAX_ORIGINAL_BYTES: usize = 400_000;
/// A parent may be any confirmed transaction, so it is bounded only by the block size.
const MAX_PARENT_BYTES: usize = 4_000_000;

/// Returns the verdict as the error so that checks can exit early with `?`.
pub(crate) fn verify(
    request: &FeeBumpRequest,
    wallet: &Wallet,
    expected_txid: Txid,
) -> Result<(), FeeBumpVerdict> {
    let tx = decode(&request.original_tx, MAX_ORIGINAL_BYTES, "original", |e| {
        unauthorized(UnauthorizedReason::MalformedTransaction, e)
    })?;
    let txid = tx.compute_txid();
    if txid != expected_txid {
        return Err(unauthorized(
            UnauthorizedReason::TxidMismatch,
            format!("transaction hashes to {txid}, expected {expected_txid}"),
        ));
    }
    if tx.input.is_empty() || tx.output.is_empty() {
        return Err(unauthorized(
            UnauthorizedReason::MalformedTransaction,
            "transaction has no inputs or no outputs".into(),
        ));
    }
    if tx.weight() > MAX_ORIGINAL_WEIGHT {
        return Err(limit_exceeded(format!("original weighs {}", tx.weight())));
    }
    if request.parent_txs.len() > tx.input.len() {
        return Err(limit_exceeded(format!("{} parents supplied", request.parent_txs.len())));
    }

    let mut outpoints = HashSet::new();
    if let Some(input) = tx.input.iter().find(|input| !outpoints.insert(input.previous_output)) {
        return Err(unauthorized(
            UnauthorizedReason::DuplicateInput,
            format!("{} is spent more than once", input.previous_output),
        ));
    }

    let prevouts = authenticated_prevouts(&tx, &request.parent_txs)?;
    let replacement = &request.replacement;
    let replacement_inputs: HashMap<OutPoint, &psbt::Input> = replacement
        .unsigned_tx
        .input
        .iter()
        .map(|input| input.previous_output)
        .zip(&replacement.inputs)
        .collect();

    let secp = Secp256k1::verification_only();
    // One cache for the whole transaction keeps the BIP143 hashes of its inputs and outputs from
    // being recomputed for every signature.
    let mut sighashes = SighashCache::new(&tx);
    for (index, input) in tx.input.iter().enumerate() {
        let psbt_input = replacement_inputs.get(&input.previous_output).ok_or_else(|| {
            FeeBumpVerdict::ReplacementRejected {
                detail: format!("original input {} is not spent", input.previous_output),
            }
        })?;
        let owner = wallet.owner_of(&prevouts[index].script_pubkey, psbt_input).ok_or_else(|| {
            unauthorized(
                UnauthorizedReason::NotWalletInput,
                format!("input {index} spends no wallet script at its PSBT derivation"),
            )
        })?;
        verify_input(&secp, &mut sighashes, &tx, index, &prevouts[index], &owner)?;
    }
    Ok(())
}

/// Looks up each spent output in the parents, which are keyed by the txid their bytes hash to,
/// so a parent cannot claim to be a transaction it is not.
fn authenticated_prevouts(
    tx: &Transaction,
    parent_txs: &[Vec<u8>],
) -> Result<Vec<TxOut>, FeeBumpVerdict> {
    let mut parents = HashMap::new();
    for (index, bytes) in parent_txs.iter().enumerate() {
        let parent = decode(bytes, MAX_PARENT_BYTES, "parent", |e| FeeBumpVerdict::MissingData {
            detail: format!("parent {index} is not a valid transaction: {e}"),
        })?;
        parents.insert(parent.compute_txid(), parent);
    }

    tx.input
        .iter()
        .map(|input| {
            let outpoint = input.previous_output;
            let parent = parents.get(&outpoint.txid).ok_or_else(|| {
                FeeBumpVerdict::MissingData {
                    detail: format!("parent {} was not supplied", outpoint.txid),
                }
            })?;
            parent.output.get(outpoint.vout as usize).cloned().ok_or_else(|| {
                unauthorized(
                    UnauthorizedReason::InvalidOutpoint,
                    format!("{} does not exist", outpoint),
                )
            })
        })
        .collect()
}

/// Checks one input's witness byte for byte against the shape the wallet's signatures produce,
/// `[empty, threshold signatures, witness script]`, then verifies the signatures with the
/// miniscript interpreter.
///
/// The interpreter checks strict DER, signature order and the empty dummy element. Each
/// signature is verified here against the BIP143 sighash, which commits to the spent amount. The
/// interpreter accepts every standard sighash type, so `SIGHASH_ALL` is checked here.
fn verify_input(
    secp: &Secp256k1<VerifyOnly>,
    sighashes: &mut SighashCache<&Transaction>,
    tx: &Transaction,
    index: usize,
    spent: &TxOut,
    owner: &Owner,
) -> Result<(), FeeBumpVerdict> {
    let input = &tx.input[index];
    if !input.script_sig.is_empty() {
        return Err(unauthorized(
            UnauthorizedReason::NonEmptyScriptSig,
            format!("input {index} has a scriptSig"),
        ));
    }

    let witness: Vec<&[u8]> = input.witness.iter().collect();
    let shape_matches = witness.len() == owner.threshold + 2
        && witness[0].is_empty()
        && witness[witness.len() - 1] == owner.witness_script.as_bytes();
    if !shape_matches {
        return Err(unauthorized(
            UnauthorizedReason::UnexpectedWitnessShape,
            format!("input {index} witness is not [empty, signatures, witness script]"),
        ));
    }
    if witness[1..=owner.threshold]
        .iter()
        .any(|signature| signature.last() != Some(&SIGHASH_ALL))
    {
        return Err(unauthorized(
            UnauthorizedReason::NonDefaultSighash,
            format!("input {index} has a signature that is not SIGHASH_ALL"),
        ));
    }

    let invalid_signature = |e: miniscript::interpreter::Error| {
        unauthorized(UnauthorizedReason::InvalidSignature, format!("input {index}: {e}"))
    };
    let interpreter = Interpreter::from_txdata(
        &spent.script_pubkey,
        &input.script_sig,
        &input.witness,
        input.sequence,
        tx.lock_time,
    )
    .map_err(invalid_signature)?;
    let verify_signature = |key_sig: &KeySigPair| {
        let KeySigPair::Ecdsa(key, signature) = key_sig else {
            return false;
        };
        sighashes
            .p2wsh_signature_hash(index, &owner.witness_script, spent.value, signature.sighash_type)
            .is_ok_and(|sighash| {
                let message = Message::from_digest(sighash.to_byte_array());
                secp.verify_ecdsa(&message, &signature.signature, &key.inner).is_ok()
            })
    };
    let mut signatures = 0;
    // The interpreter reports leftover witness elements only after the last constraint, so the
    // iterator must be drained.
    for constraint in interpreter.iter_custom(Box::new(verify_signature)) {
        match constraint.map_err(invalid_signature)? {
            SatisfiedConstraint::PublicKey {
                key_sig: KeySigPair::Ecdsa(..),
            } => signatures += 1,
            other => {
                return Err(unauthorized(
                    UnauthorizedReason::InvalidSignature,
                    format!("input {index} satisfied an unexpected constraint: {other:?}"),
                ))
            }
        }
    }
    if signatures != owner.threshold {
        return Err(unauthorized(
            UnauthorizedReason::InvalidSignature,
            format!("input {index} has {signatures} valid signatures, needs {}", owner.threshold),
        ));
    }
    Ok(())
}

fn decode(
    bytes: &[u8],
    max_bytes: usize,
    what: &str,
    malformed: impl FnOnce(String) -> FeeBumpVerdict,
) -> Result<Transaction, FeeBumpVerdict> {
    if bytes.len() > max_bytes {
        return Err(limit_exceeded(format!("{what} is {} bytes", bytes.len())));
    }
    consensus::deserialize(bytes).map_err(|e| malformed(e.to_string()))
}

fn unauthorized(reason: UnauthorizedReason, detail: String) -> FeeBumpVerdict {
    FeeBumpVerdict::OriginalUnauthorized { reason, detail }
}

fn limit_exceeded(detail: String) -> FeeBumpVerdict {
    FeeBumpVerdict::LimitExceeded { detail }
}
