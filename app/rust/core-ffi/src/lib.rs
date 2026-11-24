mod types;

use crate::types::FfiNetwork;
use bitcoin::{
    bip32::{Fingerprint, Xpriv as ExtendedPrivKey, Xpub as ExtendedPubKey},
    psbt::Psbt,
    secp256k1::ecdsa::Signature,
    Network,
};
use chaincode_delegation::change_commitment::{
    AppChangeCommitmentError, ChangeCommitmentCache, ChangeCommitmentKeyset, ChangeCommitmentState,
    ChangeCommitmentWindow,
};
use chaincode_delegation::{
    migration_sweep_psbt_with_tweaks, psbt_with_tweaks, server_account_dpub, server_root_xpub,
    sweep_psbt_with_tweaks,
};
use crypto::chacha20poly1305::{ChaCha20Poly1305Error, XChaCha20Poly1305};
use crypto::chaincode_delegation::ChaincodeDelegationError;
use crypto::crypto_box::{CryptoBox, CryptoBoxError, CryptoBoxKeyPair, CryptoBoxKeyPairError};
use crypto::ecdh::Secp256k1SharedSecret;
use crypto::frost::{signing::SigningError, FrostShare};
use crypto::hkdf::{Hkdf, HkdfError};
use crypto::keys::{extract_public_key, PublicKey, PublicKeyError, SecretKey, SecretKeyError};
use crypto::noise::{
    DhError, HardwareBackedDh, HardwareBackedKeyPair, NoiseContext, NoiseRole, NoiseWrapperError,
    PrivateKey,
};
use crypto::p256_box::{P256Box, P256BoxError, P256BoxKeyPair, P256BoxKeyPairError};
use crypto::signature_utils::{
    compact_signature_from_der, compact_signature_to_der, CompactSignature, DERSignature,
    SignatureUtilsError,
};
use crypto::signature_verifier::{SignatureVerifier, SignatureVerifierError};
use crypto::spake2::{Spake2Context, Spake2Error, Spake2Keys, Spake2Role};
use fee_bump_authorization::{
    FeeBumpRequest, FeeBumpVerdict, FeeBumpVerificationError, UnauthorizedReason,
};
use frost::{
    compute_frost_wallet_descriptor, FrostSigner, KeyCommitments, KeygenError, ShareDetails,
    ShareGenerator, SharePackage, WalletDescriptor,
};
use lightning_support::invoice::{Invoice, InvoiceError, Sha256};
use miniscript::{descriptor::DescriptorSecretKey, DescriptorPublicKey};
use std::str::FromStr;
use wsm_integrity::{WsmContext, WsmIntegrityVerifier, WsmIntegrityVerifierError};

pub fn extract_xpub_chaincode(xpub: &str) -> Result<Vec<u8>, XpubChaincodeError> {
    let extended_pubkey =
        ExtendedPubKey::from_str(xpub).map_err(|e| XpubChaincodeError::InvalidXpub {
            reason: e.to_string(),
        })?;
    Ok(extended_pubkey.chain_code.to_bytes().to_vec())
}

#[derive(Debug, thiserror::Error)]
pub enum XpubChaincodeError {
    #[error("Invalid xpub: {reason}")]
    InvalidXpub { reason: String },
}

/// The verdict as a single code. Details stay in Rust because they can contain txids and
/// descriptor parse errors.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FeeBumpOutcome {
    Approved,
    MalformedTransaction,
    TxidMismatch,
    DuplicateInput,
    InvalidOutpoint,
    NotWalletInput,
    NonEmptyScriptSig,
    UnexpectedWitnessShape,
    NonDefaultSighash,
    InvalidSignature,
    MissingData,
    LimitExceeded,
    ReplacementRejected,
    InvalidDescriptor,
    InvalidRequest,
}

pub fn verify_fee_bump(request: FeeBumpRequest) -> FeeBumpOutcome {
    match fee_bump_authorization::verify_fee_bump(request) {
        Ok(FeeBumpVerdict::Approved) => FeeBumpOutcome::Approved,
        Ok(FeeBumpVerdict::OriginalUnauthorized { reason, .. }) => match reason {
            UnauthorizedReason::MalformedTransaction => FeeBumpOutcome::MalformedTransaction,
            UnauthorizedReason::TxidMismatch => FeeBumpOutcome::TxidMismatch,
            UnauthorizedReason::DuplicateInput => FeeBumpOutcome::DuplicateInput,
            UnauthorizedReason::InvalidOutpoint => FeeBumpOutcome::InvalidOutpoint,
            UnauthorizedReason::NotWalletInput => FeeBumpOutcome::NotWalletInput,
            UnauthorizedReason::NonEmptyScriptSig => FeeBumpOutcome::NonEmptyScriptSig,
            UnauthorizedReason::UnexpectedWitnessShape => FeeBumpOutcome::UnexpectedWitnessShape,
            UnauthorizedReason::NonDefaultSighash => FeeBumpOutcome::NonDefaultSighash,
            UnauthorizedReason::InvalidSignature => FeeBumpOutcome::InvalidSignature,
        },
        Ok(FeeBumpVerdict::MissingData { .. }) => FeeBumpOutcome::MissingData,
        Ok(FeeBumpVerdict::LimitExceeded { .. }) => FeeBumpOutcome::LimitExceeded,
        Ok(FeeBumpVerdict::ReplacementRejected { .. }) => FeeBumpOutcome::ReplacementRejected,
        Err(FeeBumpVerificationError::InvalidDescriptor { .. }) => FeeBumpOutcome::InvalidDescriptor,
        Err(FeeBumpVerificationError::InvalidRequest { .. }) => FeeBumpOutcome::InvalidRequest,
    }
}

uniffi::include_scaffolding!("core");
