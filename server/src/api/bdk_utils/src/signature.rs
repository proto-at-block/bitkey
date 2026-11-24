use std::str::FromStr;

use crate::BdkUtilError;
use bdk_wallet::bitcoin::hashes::Hash;
use bdk_wallet::bitcoin::secp256k1::SecretKey;
use bdk_wallet::bitcoin::{
    bip32::ChildNumber,
    psbt::{raw::ProprietaryKey, Input, Psbt},
    secp256k1::Scalar,
    sighash::{EcdsaSighashType, SighashCache},
};
use bdk_wallet::bitcoin::{
    hashes::sha256::Hash as Sha256Hash,
    secp256k1,
    secp256k1::{ecdsa, Message, PublicKey, Secp256k1},
};
use bdk_wallet::miniscript::{descriptor::DescriptorXKey, DescriptorPublicKey};

/// The registered app spending key, rather than a key supplied by the PSBT.
pub enum AppSpendingKey<'a> {
    Legacy(&'a DescriptorPublicKey),
    Private(PublicKey),
}

impl AppSpendingKey<'_> {
    fn input_key(&self, input: &Input, signing_key: &PublicKey) -> Result<PublicKey, BdkUtilError> {
        let invalid = || BdkUtilError::InvalidPsbtAppSignature;
        let secp = Secp256k1::verification_only();
        match self {
            Self::Legacy(DescriptorPublicKey::XPub(app)) => {
                let (_, path) = input
                    .bip32_derivation
                    .get(signing_key)
                    .ok_or_else(invalid)?;
                let path = path.as_ref();
                let [ChildNumber::Normal {
                    index: chain @ 0..=1,
                }, ChildNumber::Normal { index }] = path
                    .get(path.len().saturating_sub(2)..)
                    .ok_or_else(invalid)?
                else {
                    return Err(invalid());
                };
                let app = DescriptorPublicKey::XPub(DescriptorXKey {
                    derivation_path: app
                        .derivation_path
                        .extend([ChildNumber::Normal { index: *chain }]),
                    ..app.clone()
                });
                app.at_derivation_index(*index)
                    .and_then(|key| key.derive_public_key(&secp))
                    .map(|key| key.inner)
                    .map_err(|_| invalid())
            }
            Self::Legacy(_) => Err(invalid()),
            Self::Private(app) => {
                let tweak = input
                    .proprietary
                    .get(&ProprietaryKey {
                        prefix: crate::PROPRIETARY_KEY_PREFIX.to_vec(),
                        subtype: crate::PROPRIETARY_KEY_SUBTYPE,
                        key: app.serialize().to_vec(),
                    })
                    .ok_or_else(invalid)?;
                let tweak =
                    Scalar::from_be_bytes(tweak.as_slice().try_into().map_err(|_| invalid())?)
                        .map_err(|_| invalid())?;
                app.add_exp_tweak(&secp, &tweak).map_err(|_| invalid())
            }
        }
    }
}

/// Bind a grant's signature bytes to the exact transaction and claimed input values.
/// Ownership and prevout consistency must also be checked before using the debit for policy.
/// Legacy signature hashes do not bind input values, so only native Segwit inputs are accepted.
pub fn verify_psbt_app_signatures(
    psbt: &Psbt,
    app: AppSpendingKey<'_>,
) -> Result<(), BdkUtilError> {
    if psbt.inputs.len() != psbt.unsigned_tx.input.len() || psbt.inputs.is_empty() {
        return Err(BdkUtilError::PsbtInconsistentMaps);
    }
    let invalid = || BdkUtilError::InvalidPsbtAppSignature;
    let secp = Secp256k1::verification_only();
    let mut cache = SighashCache::new(&psbt.unsigned_tx);
    for (index, input) in psbt.inputs.iter().enumerate() {
        let utxo = input.witness_utxo.as_ref().ok_or_else(invalid)?;
        if !utxo.script_pubkey.is_p2wpkh() {
            let script = input.witness_script.as_ref().ok_or_else(invalid)?;
            if !utxo.script_pubkey.is_p2wsh() || script.to_p2wsh() != utxo.script_pubkey {
                return Err(invalid());
            }
        }
        if input.partial_sigs.len() != 1 {
            return Err(invalid());
        }
        let (key, signature) = input.partial_sigs.first_key_value().ok_or_else(invalid)?;
        if signature.sighash_type != EcdsaSighashType::All
            || key.inner != app.input_key(input, &key.inner)?
        {
            return Err(invalid());
        }
        let (message, sighash_type) = psbt
            .sighash_ecdsa(index, &mut cache)
            .map_err(|_| invalid())?;
        if sighash_type != EcdsaSighashType::All {
            return Err(invalid());
        }
        secp.verify_ecdsa(&message, &signature.signature, &key.inner)
            .map_err(|_| invalid())?;
    }
    Ok(())
}

pub fn check_signature(
    message: &str,
    signature: &str,
    public_key: PublicKey,
) -> Result<(), BdkUtilError> {
    let msg = message_to_digest(message);
    let sig = ecdsa::Signature::from_str(signature)?;
    let secp = Secp256k1::new();
    let verification_result = secp.verify_ecdsa(&msg, &sig, &public_key);

    verification_result
        .map_err(|_| BdkUtilError::SignatureMismatch(message.to_string(), signature.to_string()))
}

#[cfg(feature = "test-helpers")]
pub fn sign_message(
    secp: &Secp256k1<secp256k1::All>,
    message: &str,
    secret_key: &SecretKey,
) -> String {
    let message = message_to_digest(message);
    secp.sign_ecdsa(&message, secret_key).to_string()
}

pub fn message_to_digest(message: &str) -> Message {
    let hash = Sha256Hash::hash(message.as_bytes());
    Message::from_digest(hash.to_byte_array())
}
