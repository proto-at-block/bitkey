package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.bdk.BdkTransactionMapperV2
import build.wallet.bitcoin.bdk.toBdkError
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.catchingResult
import com.github.michaelbull.result.fold
import com.github.michaelbull.result.getOrElse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import uniffi.bdk.CanonicalTx
import uniffi.bdk.LocalOutput
import uniffi.bdk.Transaction
import uniffi.bdk.Wallet as BdkV2Wallet

/**
 * Tells which of a BDK2 wallet's UTXOs are coinbase outputs, and rejects manual selections that
 * include immature ones.
 *
 * BDK2 doesn't report coinbase status on UTXOs, so it comes from the wallet's history. BDK also
 * skips its coinbase maturity check for inputs added with `addUtxo`, so without
 * [immatureSelectionError] a manual selection with an immature coinbase output would build and
 * sign, then be rejected at broadcast.
 *
 * One instance per [SpendingWalletV2Impl], sharing its [bdkWallet].
 */
internal class Bdk2CoinbaseTracker(
  private val bdkWallet: BdkV2Wallet,
  private val bdkTransactionMapperV2: BdkTransactionMapperV2,
  /** The UTXOs from the wallet's last read, if any. */
  private val cachedUtxos: StateFlow<List<BdkUtxo>?>,
) {
  // The wallet's history from the last transactions read, collected so that reading UTXOs doesn't
  // need to look transactions up again. Reads aren't serialized with syncs, so this can be older
  // than the UTXOs. Whether a transaction is a coinbase never changes, so an older history is only
  // missing transactions, and a UTXO read refreshes it when it's missing a UTXO's transaction.
  private val historyState = MutableStateFlow<TransactionHistory?>(null)

  /** Records the history the wallet just read, so [createUtxos] can use it. */
  fun recordHistory(transactions: List<CanonicalTx>) {
    historyState.value = TransactionHistory(transactions.map { it.transaction })
  }

  /**
   * Creates UTXOs from [localOutputs], marking coinbase outputs. Uses the history from
   * [recordHistory], and reads it again when that doesn't include every output's transaction.
   */
  fun createUtxos(localOutputs: List<LocalOutput>): List<BdkUtxo> {
    val history = historyState.value
      ?.takeIf { cached -> localOutputs.all { it.outpoint.txid.toString() in cached.txids } }
      ?: TransactionHistory(bdkWallet.transactions().map { it.transaction })
        .also { historyState.value = it }
    return localOutputs.map {
      bdkTransactionMapperV2.createUtxo(
        localOutput = it,
        isCoinbase = it.outpoint.txid.toString() in history.coinbaseTxids
      )
    }
  }

  /**
   * Returns an error when a [CoinSelectionStrategy.ManuallySelected] strategy includes immature
   * coinbase outputs.
   */
  fun immatureSelectionError(coinSelectionStrategy: CoinSelectionStrategy): Throwable? {
    if (coinSelectionStrategy !is CoinSelectionStrategy.ManuallySelected) return null
    return immatureSelectionError(coinSelectionStrategy.outPoints)
  }

  /** Returns an error when [method] spends immature coinbase outputs it selected. */
  fun immatureSelectionError(method: PsbtConstructionMethod): Throwable? =
    when (method) {
      is PsbtConstructionMethod.Regular -> immatureSelectionError(method.coinSelectionStrategy)
      is PsbtConstructionMethod.DrainAllFromUtxos ->
        immatureSelectionError(method.utxos.map { it.outPoint }.toSet())
      // Fee bumps and CPFP spend outputs chosen by BDK, which applies its maturity check.
      else -> null
    }

  /**
   * Returns an error when [selectedOutPoints] include immature coinbase outputs.
   *
   * Uses [cachedUtxos] and only reads UTXOs again when they don't cover the selection, so
   * building a PSBT doesn't look up each selected output in the wallet's history.
   */
  private fun immatureSelectionError(selectedOutPoints: Set<BdkOutPoint>): Throwable? {
    val utxos = cachedUtxos.value
      ?.takeIf { cached -> cached.mapTo(HashSet()) { it.outPoint }.containsAll(selectedOutPoints) }
      ?: catchingResult { createUtxos(bdkWallet.listUnspent()) }
        .getOrElse { return it.toBdkError() }
    val selectedCoinbaseUtxos = utxos.filter { it.isCoinbase && it.outPoint in selectedOutPoints }
    // The tip is only needed, and only read, when the selection has coinbase outputs.
    if (selectedCoinbaseUtxos.isEmpty()) return null

    return catchingResult { bdkWallet.latestCheckpoint().height.toLong() }.fold(
      success = { chainTipHeight ->
        selectedCoinbaseUtxos
          .filter { it.isImmatureCoinbase(chainTipHeight) }
          .map { it.outPoint }
          .toSet()
          .takeIf { it.isNotEmpty() }
          ?.let(::ImmatureCoinbaseUtxosError)
      },
      failure = { it.toBdkError() }
    )
  }

  /** Txids in the wallet's history as of one read, and which of them are coinbase transactions. */
  private class TransactionHistory(transactions: List<Transaction>) {
    val txids: Set<String> = transactions.map { it.computeTxid().toString() }.toSet()
    val coinbaseTxids: Set<String> = transactions
      .filter { it.isCoinbase() }
      .map { it.computeTxid().toString() }
      .toSet()
  }
}
