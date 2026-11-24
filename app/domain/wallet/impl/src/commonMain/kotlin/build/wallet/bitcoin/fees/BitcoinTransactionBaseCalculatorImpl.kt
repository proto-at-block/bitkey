package build.wallet.bitcoin.fees

import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.SIXTY_MINUTES
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.money.BitcoinMoney

@BitkeyInject(AppScope::class)
class BitcoinTransactionBaseCalculatorImpl : BitcoinTransactionBaseCalculator {
  override fun minimumSatsRequiredForTransaction(
    spendableAmount: BitcoinMoney,
    sendAmount: BitcoinTransactionSendAmount,
    fees: Map<EstimatedTransactionPriority, Fee>,
  ): BitcoinMoney {
    return when (sendAmount) {
      is ExactAmount -> sendAmount.money + (fees[SIXTY_MINUTES]?.amount ?: BitcoinMoney.zero())
      is SendAll -> sendAllBaseAmount(spendableAmount, fees)
    }
  }
}
