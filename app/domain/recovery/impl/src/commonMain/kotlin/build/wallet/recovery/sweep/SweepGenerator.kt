package build.wallet.recovery.sweep

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitkey.keybox.Keybox
import build.wallet.bitkey.spending.SpendingKeyset
import com.github.michaelbull.result.Result

/**
 * Generates PSBTs for sweeping funds to a new destination wallet.
 */
interface SweepGenerator {
  /**
   * @param reservedAddresses with the per-coin flag on, a legacy destination pays these addresses
   * first, in order, before it reveals new ones. Pass the addresses of a sweep round that was
   * never broadcast, so a retry doesn't use up new addresses. Ignored for private destinations,
   * which always pay /0/0, and for estimates.
   * @param excludedOutPoints with the per-coin flag on, coins to leave out: no PSBT is built for
   * them, and no address is revealed for them. Pass the coins a saved round may already have sent.
   * Ignored with the flag off, where one PSBT sweeps every coin of a keyset.
   * @param pinnedAddresses with the per-coin flag on, the address a legacy destination pays for
   * each of these coins, instead of a reserved or new one. Pass the address of a stuck transaction,
   * so its replacement pays the same address. Ignored where [reservedAddresses] is.
   */
  suspend fun generateSweep(
    keybox: Keybox,
    sweepContext: SweepContext,
    context: SweepGenerationContext = SweepGenerationContext.Real,
    reservedAddresses: List<BitcoinAddressInfo> = emptyList(),
    excludedOutPoints: Set<BdkOutPoint> = emptySet(),
    pinnedAddresses: Map<BdkOutPoint, BitcoinAddressInfo> = emptyMap(),
  ): Result<List<SweepPsbt>, SweepGeneratorError>

  /**
   * Every keyset of [keybox] a sweep can spend from, from the keybox when it has them all, or
   * otherwise from f8e, as [generateSweep] finds them.
   */
  suspend fun sourceKeysets(keybox: Keybox): Result<List<SpendingKeyset>, SweepGeneratorError>

  sealed class SweepGeneratorError : Error() {
    data class AppPrivateKeyMissing(override val cause: Throwable) : SweepGeneratorError()

    /** Something went wrong in [build.wallet.chaincode.delegation.PsbtUtils] when tweaking the psbt. */
    data class FailedToTweakPsbt(override val cause: Throwable) : SweepGeneratorError()

    /** Error listing keysets from f8e */
    data object FailedToListKeysets : SweepGeneratorError()

    /** Failed to generate a new destination address */
    data class FailedToGenerateDestinationAddress(
      override val cause: Throwable,
    ) : SweepGeneratorError()

    /** Failed to generate a psbt using BDK */
    data class BdkFailedToCreatePsbt(
      override val cause: Throwable,
      val sourceKeyset: SpendingKeyset,
    ) : SweepGeneratorError()

    data class ErrorCreatingWallet(
      override val cause: Throwable,
    ) : SweepGeneratorError()

    data class ErrorSyncingSpendingWallet(
      override val cause: Throwable,
    ) : SweepGeneratorError()

    /**
     * Private wallet keybox does not have local keysets.
     * This should never happen as private wallets require local keysets for chain code delegation.
     */
    data object PrivateWalletMissingLocalKeysets : SweepGeneratorError()
  }
}

sealed interface SweepGenerationContext {
  /**
   * Real sweep generation that uploads the destination address to F8e for monitoring.
   */
  object Real : SweepGenerationContext

  /**
   * Estimate-only sweep generation (e.g., for fee estimation) that neither reveals nor uploads a
   * destination address, since nothing will be sent to it.
   */
  data class Estimate(
    /**
     * Also sweep the active keyset, as a migration to a new keyset would. The PSBTs still pay to
     * the active keyset, which stands in for the new one.
     */
    val includeActiveKeyset: Boolean = false,
  ) : SweepGenerationContext
}
