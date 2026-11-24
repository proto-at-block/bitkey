package build.wallet.bitcoin.balance

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.transactions.TransactionsData
import build.wallet.money.BitcoinMoney

/**
 * The part of the wallet's balance the customer can send without unfreezing coins. The amount
 * screen uses it in place of [BitcoinBalance.total] once coins can be frozen: Send Max sends
 * [total] minus fees, and an amount above [total] exceeds the unlocked balance.
 *
 * Frozen coins are subtracted whether they're confirmed or pending, because [BitcoinBalance.total]
 * counts both and automatic selection skips both. There's no unfrozen counterpart of
 * [BitcoinBalance.spendable]: it counts pending change but not other pending coins, and
 * [build.wallet.bitcoin.utxo.Utxos] can't tell the two apart.
 *
 * @property total [BitcoinBalance.total] minus the value of the wallet's frozen UTXOs.
 * @property frozen The value of the wallet's frozen UTXOs.
 */
data class UnfrozenBalance(
  val total: BitcoinMoney,
  val frozen: BitcoinMoney,
)

/**
 * Returns the balance left after setting aside the UTXOs in [frozenOutPoints]. Frozen outpoints
 * that aren't among the wallet's UTXOs, such as ones already spent, are ignored.
 */
fun TransactionsData.unfrozenBalance(frozenOutPoints: Set<BdkOutPoint>): UnfrozenBalance {
  val frozen = BitcoinMoney.sats(
    utxos.all
      .filter { it.outPoint in frozenOutPoints }
      .sumOf { it.txOut.value }
  )
  val total = balance.total
  return UnfrozenBalance(
    total = if (frozen > total) BitcoinMoney.zero() else total - frozen,
    frozen = frozen
  )
}
