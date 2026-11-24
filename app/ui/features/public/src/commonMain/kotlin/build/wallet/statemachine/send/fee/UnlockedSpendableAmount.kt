package build.wallet.statemachine.send.fee

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.balance.unfrozenBalance
import build.wallet.bitcoin.transactions.TransactionsData
import build.wallet.bitcoin.transactions.spendableAmount
import build.wallet.money.BitcoinMoney

/**
 * Returns the funds a send can spend once locked coins are set aside. If the customer picked
 * coins, it's their total, as with [spendableAmount]. Otherwise it's the balance minus the coins
 * in [frozenOutPoints], because automatic selection, Send Max included, skips locked coins.
 *
 * [frozenOutPoints] comes from [build.wallet.bitcoin.metadata.FrozenOutPointsReader], which is
 * empty while coin control is off, so this matches [spendableAmount] then.
 */
internal fun TransactionsData.unlockedSpendableAmount(
  selectedOutPoints: Set<BdkOutPoint>,
  frozenOutPoints: Set<BdkOutPoint>,
): BitcoinMoney =
  if (selectedOutPoints.isEmpty() && frozenOutPoints.isNotEmpty()) {
    unfrozenBalance(frozenOutPoints).total
  } else {
    spendableAmount(selectedOutPoints)
  }
