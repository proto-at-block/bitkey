//! Which scripts belong to the wallet, decided only by deriving them from its descriptors.

use std::collections::BTreeSet;

use bitcoin::bip32::ChildNumber;
use bitcoin::secp256k1::Secp256k1;
use bitcoin::{psbt, Network, NetworkKind, Script, ScriptBuf};
use miniscript::descriptor::{DescriptorPublicKey, Wildcard, WshInner};
use miniscript::Descriptor;

use crate::{invalid_request, FeeBumpVerificationError};

/// A wallet script and the witness script and threshold of the descriptor it was derived from.
pub(crate) struct Owner {
    pub(crate) script_pubkey: ScriptBuf,
    pub(crate) witness_script: ScriptBuf,
    pub(crate) threshold: usize,
}

pub(crate) struct Wallet {
    descriptors: Vec<WalletDescriptor>,
}

impl Wallet {
    pub(crate) fn new(
        descriptors: &[String],
        network: Network,
    ) -> Result<Self, FeeBumpVerificationError> {
        let secp = Secp256k1::signing_only();
        let descriptors = descriptors
            .iter()
            .map(|descriptor| WalletDescriptor::parse(&secp, descriptor, network))
            .collect::<Result<Vec<_>, _>>()?;
        if descriptors.is_empty() {
            return Err(invalid_request("at least one descriptor is required"));
        }
        Ok(Self { descriptors })
    }

    /// Finds the wallet derivation of `script` at the derivation indices `psbt_input` gives for
    /// its keys, which are usually all the same. The indices only say where to look: the script a
    /// descriptor derives there must be `script`.
    pub(crate) fn owner_of(&self, script: &Script, psbt_input: &psbt::Input) -> Option<Owner> {
        let indices: BTreeSet<u32> = psbt_input
            .bip32_derivation
            .values()
            .filter_map(|(_, path)| match path.as_ref().last()? {
                ChildNumber::Normal { index } => Some(*index),
                ChildNumber::Hardened { .. } => None,
            })
            .collect();
        indices
            .into_iter()
            .flat_map(|index| self.descriptors.iter().filter_map(move |d| d.owner_at(index)))
            .find(|owner| owner.script_pubkey == *script)
    }
}

struct WalletDescriptor {
    descriptor: Descriptor<DescriptorPublicKey>,
    threshold: usize,
}

impl WalletDescriptor {
    fn parse<C: bitcoin::secp256k1::Signing>(
        secp: &Secp256k1<C>,
        descriptor: &str,
        network: Network,
    ) -> Result<Self, FeeBumpVerificationError> {
        let invalid = |reason: &str| FeeBumpVerificationError::InvalidDescriptor {
            reason: reason.to_string(),
        };
        // Private keys are converted to public keys and dropped with the key map.
        let (descriptor, _) = Descriptor::parse_descriptor(secp, descriptor)
            .map_err(|e| invalid(&e.to_string()))?;
        let Descriptor::Wsh(wsh) = &descriptor else {
            return Err(invalid("only wsh(sortedmulti(...)) descriptors are supported"));
        };
        let WshInner::SortedMulti(multi) = wsh.as_inner() else {
            return Err(invalid("only wsh(sortedmulti(...)) descriptors are supported"));
        };
        let network = NetworkKind::from(network);
        for key in multi.pks() {
            let DescriptorPublicKey::XPub(xpub) = key else {
                return Err(invalid("every key must be a single-path extended key"));
            };
            if xpub.wildcard != Wildcard::Unhardened {
                return Err(invalid("every key must end in an unhardened wildcard"));
            }
            if xpub.xkey.network != network {
                return Err(invalid("key network does not match the requested network"));
            }
        }
        let threshold = multi.k();
        Ok(Self { descriptor, threshold })
    }

    /// Returns `None` if the descriptor cannot be derived at `derivation_index`, so it owns
    /// nothing there.
    fn owner_at(&self, derivation_index: u32) -> Option<Owner> {
        let descriptor = self.descriptor.at_derivation_index(derivation_index).ok()?;
        let witness_script = descriptor.explicit_script().ok()?;
        Some(Owner {
            script_pubkey: ScriptBuf::new_p2wsh(&witness_script.wscript_hash()),
            witness_script,
            threshold: self.threshold,
        })
    }
}
