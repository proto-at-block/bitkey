package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.metadata.FrozenOutPointsReader
import build.wallet.catchingResult
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.mapError
import uniffi.bdk.ChainPosition
import uniffi.bdk.OutPoint
import uniffi.bdk.Txid
import uniffi.bdk.Psbt as BdkV2Psbt
import uniffi.bdk.Wallet as BdkV2Wallet

/**
 * Keeps the customer's frozen UTXOs out of [SpendingWalletV2Impl]'s transactions.
 *
 * BDK's `unspendable` list only filters the coins BDK picks itself: an outpoint passed to
 * `addUtxo` is spent even when it's also unspendable. So automatic selection gets the frozen
 * outpoints as unspendable, and a build that names its inputs is rejected if one of them is frozen.
 *
 * Fails closed: if freeze states can't be read, the build fails with
 * [SpendingWalletV2Error.FrozenUtxosUnavailable] rather than risk spending a frozen coin. Frozen
 * outpoints are only ever compared with outpoints BDK reports, never parsed, so a malformed one
 * from a corrupted backup matches nothing and has no effect.
 */
internal class Bdk2FrozenUtxoGuard(
  private val bdkWallet: BdkV2Wallet,
  private val frozenOutPointsReader: FrozenOutPointsReader,
) {
  /**
   * Returns the outpoints to pass to `TxBuilder.unspendable` for a build with [strategy], after
   * checking that none of the inputs [strategy] names is frozen. Builds that may spend frozen
   * UTXOs, [CoinSelectionStrategy.IncludeFrozen] and manual selections with
   * [CoinSelectionStrategy.ManuallySelected.includeFrozen] set, get an empty list without reading
   * freeze states.
   */
  suspend fun unspendableFor(
    strategy: CoinSelectionStrategy,
  ): Result<List<OutPoint>, SpendingWalletV2Error> =
    coroutineBinding {
      if (strategy.includesFrozen()) return@coroutineBinding emptyList()
      val frozen = frozenOutPoints().bind()
      rejectFrozen(strategy.namedOutPoints(), frozen).bind()
      if (frozen.isEmpty()) return@coroutineBinding emptyList()
      // Take the outpoints from the wallet's own UTXOs rather than parsing the frozen ones, which
      // can come from a corrupted backup with txids BDK can't parse. Those match no UTXO.
      catchingResult {
        bdkWallet.listUnspent()
          .map { it.outpoint }
          .filter { it.toBdkOutPoint() in frozen }
      }.mapError { SpendingWalletV2Error.FrozenUtxosUnavailable(it) }
        .bind()
    }

  /**
   * Fails if [built], from a build with [strategy], spends a frozen UTXO. Run it after `finish`
   * and before signing. [unspendableFor] only lists the frozen coins the wallet had when it was
   * called, so a sync that adds a frozen coin before `finish` would let BDK pick it.
   */
  suspend fun checkBuilt(
    strategy: CoinSelectionStrategy,
    built: BdkV2Psbt,
  ): Result<Unit, SpendingWalletV2Error> =
    coroutineBinding {
      if (strategy.includesFrozen()) return@coroutineBinding
      val frozen = frozenOutPoints().bind()
      if (frozen.isEmpty()) return@coroutineBinding
      val inputs = catchingResult {
        built.extractTx().input().map { it.previousOutput.toBdkOutPoint() }
      }.mapError { SpendingWalletV2Error.FrozenUtxosUnavailable(it) }
        .bind()
      rejectFrozen(inputs, frozen).bind()
    }

  /**
   * Fails if any of [outPoints] is frozen. For builds that spend only the inputs they name, such
   * as consolidation and CPFP.
   */
  suspend fun checkNotFrozen(
    outPoints: Collection<BdkOutPoint>,
  ): Result<Unit, SpendingWalletV2Error> =
    coroutineBinding {
      rejectFrozen(outPoints, frozenOutPoints().bind()).bind()
    }

  /**
   * Fails if [replacement] spends a frozen UTXO that the transaction [originalTxid] doesn't, or if
   * it would replace frozen outputs.
   *
   * bdk-ffi's `BumpFeeTxBuilder` has no `unspendable`, and BDK adds wallet UTXOs when the
   * original's inputs can't cover the higher fee, so it can pick a frozen one. The replacement is
   * rejected instead. Inputs the original already spends are allowed: they aren't in the wallet's
   * UTXOs to freeze anymore, and the replacement has to spend them.
   *
   * Replacing the original also replaces its outputs, and those of its unconfirmed descendants,
   * which are evicted with it. A frozen coin among them would come back under a new outpoint,
   * unfrozen and maybe smaller, so the fee bump is rejected until the customer unfreezes it. Only
   * the wallet's unspent coins count: a freeze record for an output that doesn't exist or is
   * already spent protects no coin, and has no coin row to clear it from.
   */
  suspend fun checkFeeBump(
    originalTxid: Txid,
    replacement: BdkV2Psbt,
  ): Result<Unit, Throwable> =
    coroutineBinding {
      val frozen = frozenOutPoints().bind()
      if (frozen.isEmpty()) return@coroutineBinding

      val replacedFrozenCount = catchingResult {
        val replacedTxids = replacedTxids(originalTxid)
        bdkWallet.listUnspent()
          .map { it.outpoint.toBdkOutPoint() }
          .count { it.txid in replacedTxids && it in frozen }
      }.bind()
      if (replacedFrozenCount > 0) {
        Err(SpendingWalletV2Error.FrozenOutputsReplaced(replacedFrozenCount)).bind()
      }

      val addedInputs = catchingResult {
        val originalInputs = bdkWallet.getTx(originalTxid)
          ?.transaction
          ?.input()
          .orEmpty()
          .map { it.previousOutput.toBdkOutPoint() }
          .toSet()
        replacement.extractTx().input()
          .map { it.previousOutput.toBdkOutPoint() }
          .filterNot { it in originalInputs }
      }.bind()
      rejectFrozen(addedInputs, frozen).bind()
    }

  /** [originalTxid] and the txids of its unconfirmed descendants, which a replacement evicts. */
  private fun replacedTxids(originalTxid: Txid): Set<String> {
    val unconfirmed = bdkWallet.transactions()
      .filter { it.chainPosition is ChainPosition.Unconfirmed }
      .map { it.transaction }
    val replaced = mutableSetOf(originalTxid.toString())
    do {
      val descendants = unconfirmed.filter { tx ->
        tx.input().any { it.previousOutput.txid.toString() in replaced }
      }.map { it.computeTxid().toString() }
    } while (replaced.addAll(descendants))
    return replaced
  }

  private suspend fun frozenOutPoints(): Result<Set<BdkOutPoint>, SpendingWalletV2Error> =
    frozenOutPointsReader.frozenOutPoints()
      .mapError { SpendingWalletV2Error.FrozenUtxosUnavailable(it) }

  private fun rejectFrozen(
    inputs: Collection<BdkOutPoint>,
    frozen: Set<BdkOutPoint>,
  ): Result<Unit, SpendingWalletV2Error> {
    val frozenInputCount = inputs.toSet().count { it in frozen }
    return if (frozenInputCount == 0) {
      Ok(Unit)
    } else {
      Err(SpendingWalletV2Error.FrozenUtxosSpent(frozenInputCount))
    }
  }

  private fun CoinSelectionStrategy.includesFrozen(): Boolean =
    this == CoinSelectionStrategy.IncludeFrozen ||
      (this is CoinSelectionStrategy.ManuallySelected && includeFrozen)

  private fun CoinSelectionStrategy.namedOutPoints(): List<BdkOutPoint> =
    when (this) {
      CoinSelectionStrategy.Default, CoinSelectionStrategy.IncludeFrozen -> emptyList()
      is CoinSelectionStrategy.Strict -> inputs.map { it.outpoint }
      is CoinSelectionStrategy.Preselected -> inputs.map { it.outpoint }
      is CoinSelectionStrategy.ManuallySelected -> outPoints.toList()
    }

  private fun OutPoint.toBdkOutPoint() = BdkOutPoint(txid = txid.toString(), vout = vout)
}
