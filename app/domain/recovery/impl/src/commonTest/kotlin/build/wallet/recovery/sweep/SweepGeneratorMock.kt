package build.wallet.recovery.sweep

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitkey.keybox.Keybox
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.recovery.sweep.SweepGenerator.SweepGeneratorError
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

class SweepGeneratorMock : SweepGenerator {
  var generateSweepResult: Result<List<SweepPsbt>, SweepGeneratorError>? = null
  val generationContexts = mutableListOf<SweepGenerationContext>()

  /** The coins each real generation left out and the addresses it pinned, in call order. */
  val generateSweepCalls = mutableListOf<Pair<Set<BdkOutPoint>, Map<BdkOutPoint, BitcoinAddressInfo>>>()

  /** Answers each generation from its left-out coins and pinned addresses, ahead of [generateSweepResult]. */
  var onGenerateSweep: (
    (Set<BdkOutPoint>, Map<BdkOutPoint, BitcoinAddressInfo>) -> Result<List<SweepPsbt>, SweepGeneratorError>
  )? = null

  var sourceKeysetsResult: Result<List<SpendingKeyset>, SweepGeneratorError> = Ok(emptyList())

  override suspend fun generateSweep(
    keybox: Keybox,
    sweepContext: SweepContext,
    context: SweepGenerationContext,
    reservedAddresses: List<BitcoinAddressInfo>,
    excludedOutPoints: Set<BdkOutPoint>,
    pinnedAddresses: Map<BdkOutPoint, BitcoinAddressInfo>,
  ): Result<List<SweepPsbt>, SweepGeneratorError> {
    generationContexts += context
    generateSweepCalls += excludedOutPoints to pinnedAddresses
    onGenerateSweep?.let { return it(excludedOutPoints, pinnedAddresses) }
    return generateSweepResult ?: Ok(listOf())
  }

  override suspend fun sourceKeysets(keybox: Keybox) = sourceKeysetsResult

  fun reset() {
    generateSweepResult = null
    generationContexts.clear()
    generateSweepCalls.clear()
    onGenerateSweep = null
    sourceKeysetsResult = Ok(emptyList())
  }
}
