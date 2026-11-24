package build.wallet.bitcoin.utxo

import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.metadata.UtxoFreezeState
import build.wallet.bitcoin.metadata.UtxoLabel
import build.wallet.bitcoin.metadata.UtxoLabelAssignment
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.metadata.frozenOutPoints
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.metadata.withLowercaseTxid
import build.wallet.bitcoin.transactions.BitcoinTransaction
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.money.BitcoinMoney

/**
 * A wallet UTXO with its coin control metadata.
 *
 * @property sourceTransaction the wallet transaction that created this UTXO, if known.
 * @property labels in [UtxoLabel.creationOrder].
 */
data class WalletUtxo(
  val utxo: BdkUtxo,
  val sourceTransaction: BitcoinTransaction?,
  val labels: Set<UtxoLabel>,
  val isFrozen: Boolean,
) {
  val outPoint: WalletUtxoOutPoint = utxo.outPoint.toWalletUtxoOutPoint()
  val amount: BitcoinMoney get() = BitcoinMoney.sats(utxo.txOut.value)
}

data class WalletUtxos(
  val confirmed: List<WalletUtxo>,
  val unconfirmed: List<WalletUtxo>,
) {
  val all: List<WalletUtxo> get() = confirmed + unconfirmed
}

/**
 * Joins the wallet's UTXOs with their labels and freeze state. A UTXO is confirmed when its
 * source transaction is. Assignments of labels that no longer exist are ignored.
 */
fun walletUtxosOf(
  utxos: List<BdkUtxo>,
  transactions: List<BitcoinTransaction>,
  labels: List<UtxoLabel>,
  labelAssignments: List<UtxoLabelAssignment>,
  freezeStates: List<UtxoFreezeState>,
): WalletUtxos {
  val labelsById = labels.associateBy { it.id }
  val labelsByOutPoint = labelAssignments
    .filter { it.isAssigned }
    .groupBy(keySelector = { it.outPoint }, valueTransform = { labelsById[it.labelId] })
    .mapValues { (_, outPointLabels) ->
      outPointLabels.filterNotNull().sortedWith(UtxoLabel.creationOrder).toSet()
    }
  val frozenOutPoints = freezeStates.frozenOutPoints()
  val transactionsById = transactions.associateBy { it.id }

  val (confirmed, unconfirmed) = utxos
    .map { utxo ->
      val outPoint = utxo.outPoint.toWalletUtxoOutPoint()
      WalletUtxo(
        utxo = utxo,
        sourceTransaction = transactionsById[utxo.outPoint.txid],
        labels = labelsByOutPoint[outPoint].orEmpty(),
        isFrozen = outPoint.withLowercaseTxid() in frozenOutPoints
      )
    }
    .partition { it.sourceTransaction?.confirmationStatus is Confirmed }
  return WalletUtxos(confirmed = confirmed, unconfirmed = unconfirmed)
}
