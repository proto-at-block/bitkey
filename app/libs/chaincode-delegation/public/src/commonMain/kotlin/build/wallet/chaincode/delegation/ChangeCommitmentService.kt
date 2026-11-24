package build.wallet.chaincode.delegation

import build.wallet.bitcoin.transactions.Psbt

/**
 * Owns the disposable, in-memory commitment tree shared by registration and proof preparation.
 * Account lifecycle operations must clear it before changing or deleting account data.
 * This service retains public derivation material, never private signing keys.
 */
interface ChangeCommitmentService {
  /** Validates finalized change indices without allocating an address or requiring coverage. */
  fun changeOutputIndices(
    psbt: Psbt,
    keyset: ChangeCommitmentKeyset,
  ): ChaincodeDelegationResult<ChangeCommitmentChangeOutputs>

  /** Computes a registration root using the shared scalar-only derivation. The cache is disposable. */
  fun changeCommitmentRoot(
    keyset: ChangeCommitmentKeyset,
    window: ChangeCommitmentWindow,
  ): ChaincodeDelegationResult<String>

  /**
   * Rebuilds proofs for final subtype-0 bytes and actual change output derivation indexes.
   * Call after every output/tweak/fee-bump rebuild and whenever the active commitment changes.
   * The caller must supply the current authoritative registration.
   */
  fun psbtWithChangeProofs(
    psbt: Psbt,
    keyset: ChangeCommitmentKeyset,
    commitment: ChangeCommitmentState,
  ): ChaincodeDelegationResult<String>

  fun clearChangeCommitmentCache()
}
