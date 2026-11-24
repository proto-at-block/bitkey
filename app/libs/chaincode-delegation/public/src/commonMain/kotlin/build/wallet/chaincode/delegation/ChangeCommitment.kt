package build.wallet.chaincode.delegation

import build.wallet.bitcoin.keys.DescriptorPublicKey

/** Public derivation material. Cache identity includes these keys, not just [keysetId]. */
data class ChangeCommitmentKeyset(
  val keysetId: String,
  val appAccountDpub: DescriptorPublicKey,
  val serverRootXpub: String,
  val hwAccountDpub: DescriptorPublicKey,
)

/** Half-open registration range, bounded by the app and W3 supported computation limit. */
data class ChangeCommitmentWindow(
  val rangeStart: Long,
  val rangeEnd: Long,
  val leafVersion: Int,
) {
  /** Fixed native resource bound, exposed read-only for the Swift adapter. */
  val supportedWindowSize: Long get() = SUPPORTED_WINDOW_SIZE

  fun isValid(): Boolean = rangeStart >= 0 && rangeStart < rangeEnd &&
    rangeEnd <= NON_HARDENED_END && rangeEnd - rangeStart <= SUPPORTED_WINDOW_SIZE &&
      leafVersion == LEAF_VERSION

  companion object {
    /**
     * Mirrors core/crypto/change_commitment_limits.json, checked by a shared-source conformance test.
     * This is an engine bound; production registration sizes still require rollout validation.
     */
    const val SUPPORTED_WINDOW_SIZE: Long = 4096
    const val NON_HARDENED_END: Long = 2_147_483_648L
    const val LEAF_VERSION: Int = 1

    /** Rollout configuration must be a whole, positive size within the native engine bound. */
    fun configuredSize(value: Double): Long? =
      value.takeIf {
        it in 1.0..SUPPORTED_WINDOW_SIZE.toDouble() && it == it.toLong().toDouble()
      }?.toLong()
  }
}

/** Current authenticated registration; never replace [root] with a locally generated value. */
data class ChangeCommitmentState(
  val root: String,
  val window: ChangeCommitmentWindow,
)

/** Only validated indices from the exact PSBT; no predicted allocator state. */
data class ChangeCommitmentChangeOutputs(val indices: List<Long>)
