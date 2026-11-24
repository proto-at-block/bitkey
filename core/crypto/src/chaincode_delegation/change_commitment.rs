//! BKCC1 commitments to index-ordered, cumulative CCDT tweak triples.

use bitcoin::{
    bip32::{ChildNumber, Xpub},
    secp256k1::{All, PublicKey, Scalar, Secp256k1, SecretKey},
};
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256, Sha512};
use thiserror::Error;

use super::{common::tweak_from_path, get_account_path, ChaincodeDelegationError, Keyset};

pub const LEAF_VERSION: u8 = 1;
pub const PROOF_CODEC_VERSION: u8 = 1;
pub const MAX_PROOF_SIBLINGS: usize = 31;
const INDEX_END: u32 = 1 << 31;
const TAG: &[u8] = b"BKCC1";

pub type Hash = [u8; 32];
/// Cumulative scalars in app, hardware, server order, matching CCDT subtype 0.
pub type TweakTriple = [Scalar; 3];
pub type Result<T> = std::result::Result<T, ChangeCommitmentError>;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum ChangeCommitmentError {
    #[error("Invalid non-hardened change range")]
    InvalidRange,
    #[error("Change range exceeds the window limit")]
    WindowTooLarge,
    #[error("Unsupported change commitment leaf version: {0}")]
    UnsupportedLeafVersion(u8),
    #[error("Unsupported change proof codec version: {0}")]
    UnsupportedProofVersion(u8),
    #[error("Invalid change proof")]
    InvalidProof,
    #[error("Unable to allocate change commitment tree")]
    Allocation,
    #[error(transparent)]
    Derivation(#[from] Box<ChaincodeDelegationError>),
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ChangeRange {
    start: u32,
    end: u32,
}

impl ChangeRange {
    pub fn new(start: u32, count: u32, max_window: u32) -> Result<Self> {
        let end = start
            .checked_add(count)
            .filter(|end| count != 0 && *end <= INDEX_END)
            .ok_or(ChangeCommitmentError::InvalidRange)?;
        if count > max_window {
            return Err(ChangeCommitmentError::WindowTooLarge);
        }
        Ok(Self { start, end })
    }

    pub fn start(self) -> u32 {
        self.start
    }

    pub fn end(self) -> u32 {
        self.end
    }

    pub fn count(self) -> u32 {
        self.end - self.start
    }
}

#[derive(Clone, Debug)]
struct TweakBranch {
    xpub: Xpub,
    prefix_tweak: Scalar,
}

impl TweakBranch {
    fn new(secp: &Secp256k1<All>, base: Xpub, prefix: &[ChildNumber]) -> Result<Self> {
        let (prefix_tweak, xpub) = tweak_from_path(secp, base, prefix).map_err(Box::new)?;
        Ok(Self { xpub, prefix_tweak })
    }

    fn tweak(&self, index: u32) -> Result<Scalar> {
        let mut hmac = Hmac::<Sha512>::new_from_slice(&self.xpub.chain_code[..])
            .expect("HMAC accepts any key length");
        hmac.update(&self.xpub.public_key.serialize());
        hmac.update(&index.to_be_bytes());
        let digest = hmac.finalize().into_bytes();
        accumulate_tweak(self.prefix_tweak, &digest[..32])
    }
}

fn accumulate_tweak(prefix: Scalar, step: &[u8]) -> Result<Scalar> {
    SecretKey::from_slice(step)
        .and_then(|step| step.add_tweak(&prefix))
        .map(Scalar::from)
        .map_err(|error| {
            Box::new(ChaincodeDelegationError::TweakComputation {
                reason: format!("Failed to compute cumulative tweak: {error}"),
            })
            .into()
        })
}

/// Caches the six fixed prefix derivations; terminal indexes require no EC operations.
#[derive(Clone, Debug)]
pub struct ChangeTweakDerivation {
    branches: [TweakBranch; 3],
    context: Hash,
}

impl ChangeTweakDerivation {
    pub fn new(secp: &Secp256k1<All>, keyset: &Keyset) -> Result<Self> {
        let app = keyset.app_account_xpub_with_origin.xpub;
        let hardware = keyset.hw_descriptor_public_keys.account_xpub();
        let server = keyset.server_root_xpub;
        let change = [ChildNumber::Normal { index: 1 }];
        let server_path = get_account_path(server.network).extend(change);
        Ok(Self {
            branches: [
                TweakBranch::new(secp, app, &change)?,
                TweakBranch::new(secp, hardware, &change)?,
                TweakBranch::new(secp, server, server_path.as_ref())?,
            ],
            context: keyset_context(&[app.public_key, hardware.public_key, server.public_key]),
        })
    }

    pub fn context(&self) -> Hash {
        self.context
    }

    pub fn tweaks(&self, index: u32) -> Result<TweakTriple> {
        if index >= INDEX_END {
            return Err(ChangeCommitmentError::InvalidRange);
        }
        Ok([
            self.branches[0].tweak(index)?,
            self.branches[1].tweak(index)?,
            self.branches[2].tweak(index)?,
        ])
    }
}

pub fn keyset_context(base_keys: &[PublicKey; 3]) -> Hash {
    let mut hash = Sha256::new();
    hash.update(TAG);
    hash.update([2]);
    for key in base_keys {
        hash.update(key.serialize());
    }
    hash.finalize().into()
}

pub fn leaf_hash(context: &Hash, tweaks: &TweakTriple) -> Hash {
    let mut hash = Sha256::new();
    hash.update(TAG);
    hash.update([0]);
    hash.update(context);
    for tweak in tweaks {
        hash.update(tweak.to_be_bytes());
    }
    hash.finalize().into()
}

pub fn node_hash(left: &Hash, right: &Hash) -> Hash {
    let mut hash = Sha256::new();
    hash.update(TAG);
    hash.update([1]);
    hash.update(left);
    hash.update(right);
    hash.finalize().into()
}

/// The root, range, and leaf version must come from authenticated registration metadata.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ChangeCommitment {
    root: Hash,
    range: ChangeRange,
}

impl ChangeCommitment {
    pub fn new(root: Hash, range: ChangeRange, leaf_version: u8) -> Result<Self> {
        if leaf_version != LEAF_VERSION {
            return Err(ChangeCommitmentError::UnsupportedLeafVersion(leaf_version));
        }
        Ok(Self { root, range })
    }

    pub fn root(&self) -> Hash {
        self.root
    }

    pub fn range(&self) -> ChangeRange {
        self.range
    }

    /// Returns the authenticated absolute index. Spend-time ceiling policy belongs to the caller.
    pub fn verify(&self, context: &Hash, tweaks: &TweakTriple, proof: &ChangeProof) -> Result<u32> {
        let mut position = proof.leaf_position;
        let mut last = self.range.count() - 1;
        if position > last {
            return Err(ChangeCommitmentError::InvalidProof);
        }
        let mut hash = leaf_hash(context, tweaks);
        for sibling in &proof.siblings {
            if last == 0 {
                return Err(ChangeCommitmentError::InvalidProof);
            }
            if position & 1 == 1 || position == last {
                hash = node_hash(sibling, &hash);
                while position != 0 && position & 1 == 0 {
                    position >>= 1;
                    last >>= 1;
                }
            } else {
                hash = node_hash(&hash, sibling);
            }
            position >>= 1;
            last >>= 1;
        }
        if last != 0 || hash != self.root {
            return Err(ChangeCommitmentError::InvalidProof);
        }
        self.range
            .start
            .checked_add(proof.leaf_position)
            .ok_or(ChangeCommitmentError::InvalidRange)
    }
}

/// CCDT subtype 1: version || relative u32-LE position || leaf-to-root 32-byte siblings.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ChangeProof {
    leaf_position: u32,
    siblings: Vec<Hash>,
}

impl ChangeProof {
    pub fn decode(bytes: &[u8]) -> Result<Self> {
        if bytes.len() < 5
            || !(bytes.len() - 5).is_multiple_of(32)
            || bytes.len() > 5 + 32 * MAX_PROOF_SIBLINGS
        {
            return Err(ChangeCommitmentError::InvalidProof);
        }
        if bytes[0] != PROOF_CODEC_VERSION {
            return Err(ChangeCommitmentError::UnsupportedProofVersion(bytes[0]));
        }
        Ok(Self {
            leaf_position: u32::from_le_bytes(bytes[1..5].try_into().unwrap()),
            siblings: bytes[5..]
                .chunks_exact(32)
                .map(|hash| hash.try_into().unwrap())
                .collect(),
        })
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut bytes = Vec::with_capacity(5 + 32 * self.siblings.len());
        bytes.push(PROOF_CODEC_VERSION);
        bytes.extend_from_slice(&self.leaf_position.to_le_bytes());
        for sibling in &self.siblings {
            bytes.extend_from_slice(sibling);
        }
        bytes
    }

    pub fn leaf_position(&self) -> u32 {
        self.leaf_position
    }
}

/// Retains the tree for app-side proof generation; odd nodes are promoted without duplication.
#[derive(Clone, Debug)]
pub struct ChangeCommitmentTree {
    commitment: ChangeCommitment,
    levels: Vec<Vec<Hash>>,
}

impl ChangeCommitmentTree {
    pub fn new(
        derivation: &ChangeTweakDerivation,
        range: ChangeRange,
        leaf_version: u8,
    ) -> Result<Self> {
        let mut commitment = ChangeCommitment::new([0; 32], range, leaf_version)?;
        let mut leaves = Vec::new();
        leaves
            .try_reserve_exact(range.count() as usize)
            .map_err(|_| ChangeCommitmentError::Allocation)?;
        for index in range.start..range.end {
            leaves.push(leaf_hash(&derivation.context, &derivation.tweaks(index)?));
        }
        let levels = build_levels(leaves)?;
        commitment.root = levels.last().unwrap()[0];
        Ok(Self { commitment, levels })
    }

    pub fn commitment(&self) -> &ChangeCommitment {
        &self.commitment
    }

    pub fn proof(&self, index: u32) -> Result<ChangeProof> {
        let range = self.commitment.range;
        if !(range.start..range.end).contains(&index) {
            return Err(ChangeCommitmentError::InvalidRange);
        }
        let leaf_position = index - range.start;
        let mut position = leaf_position as usize;
        let mut siblings = Vec::new();
        for level in &self.levels[..self.levels.len() - 1] {
            if let Some(sibling) = level.get(position ^ 1) {
                siblings.push(*sibling);
            }
            position >>= 1;
        }
        Ok(ChangeProof {
            leaf_position,
            siblings,
        })
    }
}

fn build_levels(leaves: Vec<Hash>) -> Result<Vec<Vec<Hash>>> {
    let mut levels = vec![leaves];
    while levels.last().unwrap().len() > 1 {
        let previous = levels.last().unwrap();
        let mut next = Vec::new();
        next.try_reserve_exact(previous.len().div_ceil(2))
            .map_err(|_| ChangeCommitmentError::Allocation)?;
        for pair in previous.chunks(2) {
            next.push(if pair.len() == 2 {
                node_hash(&pair[0], &pair[1])
            } else {
                pair[0]
            });
        }
        levels.push(next);
    }
    Ok(levels)
}

#[cfg(test)]
mod tests;
