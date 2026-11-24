package build.wallet.bitcoin.fees

import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.money.BitcoinMoney

interface BitcoinTransactionBaseCalculator {
  /**
   * Calculates a "base" amount needed for this transaction to even be possible.
   *
   * 1. If exact, we add the user's desired `sendAmount` with the _slowest_ (and likely lowest) fee
   * amount.
   * 2. If sending all, we use [sendAllBaseAmount]: the [spendableAmount] minus the highest fee it
   * can fund without leaving a dust output. If it is negative, no speed leaves a sendable output
   * and the customer has insufficient funds.
   *
   * @param spendableAmount the funds the transaction can spend: the wallet balance, or the
   * selected UTXOs' total when the customer picked coins.
   */
  fun minimumSatsRequiredForTransaction(
    spendableAmount: BitcoinMoney,
    sendAmount: BitcoinTransactionSendAmount,
    fees: Map<EstimatedTransactionPriority, Fee>,
  ): BitcoinMoney
}

/**
 * Returns the amount a send-all sends at the highest fee in [fees] that [spendableAmount] can
 * fund, meaning the send-all output left after that fee isn't dust for any recipient. When it can
 * fund none of them, the result is negative: the shortfall at the cheapest fee.
 *
 * A send-all sends a different amount at each speed: [spendableAmount] minus that speed's fee.
 * Fee options are checked against one base amount, and checking each against the amount at the
 * highest fundable fee keeps every speed [spendableAmount] can fund affordable. Fees aren't
 * always ordered by speed, so a slower speed that would leave a dust output, or costs more than
 * the funds, doesn't block the speeds that fit and stays unaffordable itself.
 */
fun sendAllBaseAmount(
  spendableAmount: BitcoinMoney,
  fees: Map<EstimatedTransactionPriority, Fee>,
): BitcoinMoney {
  val feeAmounts = fees.values.map { fee -> fee.amount }
  val fundableFee = feeAmounts
    .filter { fee -> spendableAmount - fee >= SEND_ALL_MIN_OUTPUT }
    .maxByOrNull { it.value }
  if (fundableFee != null) return spendableAmount - fundableFee

  val lowestFee = feeAmounts.minByOrNull { it.value } ?: return spendableAmount
  return spendableAmount - lowestFee - SEND_ALL_MIN_OUTPUT
}

/**
 * The smallest send-all output that isn't dust for any recipient: the native SegWit (P2WPKH)
 * dust threshold, the lowest of the standard address types. An output below it is dust whatever
 * the recipient, so filtering on it never disables a speed that could be built. Legacy and
 * Taproot recipients have higher thresholds, and BDK still rejects those outputs when building.
 */
private val SEND_ALL_MIN_OUTPUT = BitcoinMoney.sats(294)
