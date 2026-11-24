package build.wallet.bitcoin.transactions

import androidx.compose.runtime.Immutable
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import kotlinx.collections.immutable.ImmutableList

/**
 * Represents the balance and transaction data for the active wallet.
 *
 * Tracks the wallet bitcoin balance and on-chain transaction history associated with the active wallet.
 * Currently, only the active keyset is utilized to manage balance and transactions, inactive
 * keysets are not currently taken into consideration.
 *
 * @property balance The Bitcoin balance of the active wallet.
 * @property transactions The on-chain Bitcoin transaction history of the active wallet.
 */
@Immutable
data class TransactionsData(
  val balance: BitcoinBalance,
  val fiatBalance: FiatMoney?,
  val transactions: ImmutableList<BitcoinTransaction>,
  val utxos: Utxos,
)

/**
 * Returns the funds a send can spend: the total of the wallet UTXOs at [selectedOutPoints] when
 * the customer picked coins, otherwise the whole balance. A send-all drains exactly this amount.
 */
fun TransactionsData.spendableAmount(selectedOutPoints: Set<BdkOutPoint>): BitcoinMoney {
  if (selectedOutPoints.isEmpty()) return balance.total
  return utxos.all
    .filter { utxo -> utxo.outPoint in selectedOutPoints }
    .fold(BitcoinMoney.zero()) { total, utxo -> total + BitcoinMoney.sats(utxo.txOut.value.toLong()) }
}
