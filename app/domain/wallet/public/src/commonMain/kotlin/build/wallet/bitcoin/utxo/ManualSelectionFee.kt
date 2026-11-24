package build.wallet.bitcoin.utxo

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.money.BitcoinMoney
import kotlin.math.ceil

/**
 * Transaction sizes for Bitkey's `wsh(sortedmulti(2, ...))` wallet, as BDK counts them when it
 * builds a transaction.
 */
object MultisigTransactionSize {
  /**
   * Upper bound on a 2-of-3 P2WSH witness, from miniscript's `max_weight_to_satisfy`: the
   * witness script push (1 + 105 bytes), the `CHECKMULTISIG` dummy (1), and two 73-byte
   * signature pushes. Witness bytes count as one weight unit each.
   */
  const val WITNESS_SIZE_BYTES = 253

  /**
   * An input without its witness: outpoint, empty script sig, and sequence (41 bytes at four
   * weight units each), plus the one-byte witness item count. BDK's
   * `TxIn::default().segwit_weight()`.
   */
  const val INPUT_BASE_WEIGHT = 165

  /** One wallet input, including its witness. */
  const val INPUT_WEIGHT = INPUT_BASE_WEIGHT + WITNESS_SIZE_BYTES

  /** Version, input and output counts, and lock time. BDK leaves out the segwit marker. */
  const val TRANSACTION_OVERHEAD_WEIGHT = 10 * 4

  /** A P2WSH output: amount (8), script length (1), and script (34). */
  const val P2WSH_OUTPUT_VBYTES = 43

  /**
   * The recipient output. Its script depends on the address, so this budgets for the largest
   * standard one (P2WSH or P2TR, 43 vB). Other address types are a few vbytes smaller, which only
   * overestimates the fee slightly.
   */
  const val RECIPIENT_OUTPUT_VBYTES = P2WSH_OUTPUT_VBYTES

  /** Change goes back to the wallet's own P2WSH script. */
  const val CHANGE_OUTPUT_VBYTES = P2WSH_OUTPUT_VBYTES

  /**
   * Bitcoin Core's dust threshold for a P2WSH output at the default 3 sat/vB dust relay fee.
   * BDK drops change below this and gives it to the miner.
   */
  const val P2WSH_DUST_LIMIT_SATS = 330L

  /**
   * The largest standard dust threshold: Bitcoin Core's for a P2PKH output at the default
   * 3 sat/vB dust relay fee. A send-all's drain output pays the recipient, whose address type
   * isn't known when coins are chosen, so the selection has to leave at least this much after
   * fees for BDK to build it.
   */
  const val RECIPIENT_DUST_LIMIT_SATS = 546L
}

/**
 * Estimates the fee BDK charges for a transaction that spends exactly the selected coins, without
 * building a PSBT. Building one reserves a change address, so a screen that recomputes the fee
 * on every selection change can't afford to.
 *
 * This follows `bdk_wallet` `create_tx` and its coin selection: a fee for the transaction without
 * inputs, plus one for each input, plus one for the change output when the leftover after
 * fees isn't dust. A leftover that is dust goes to the fee. Each part is rounded up separately,
 * the way BDK rounds them. The fee screen still estimates exactly from a real PSBT afterwards.
 *
 * Like BDK, this only counts this transaction's own size. It doesn't add fee for a pending
 * coin's parent that paid a low fee.
 */
object ManualSelectionFee {
  /**
   * @param inputCount how many coins are selected. Counts below one are treated as one, so the
   * fee shown before anything is selected already includes the first input.
   * @param selectedAmount the selected coins' total, which decides whether there's change.
   */
  fun estimate(
    inputCount: Int,
    selectedAmount: BitcoinMoney,
    sendAmount: BitcoinTransactionSendAmount,
    feeRate: FeeRate,
  ): BitcoinMoney {
    val satsPerKwu = ceil(feeRate.satsPerVByte.toDouble() * 250.0).toLong()
    val inputsFee =
      feeForWeight(satsPerKwu, MultisigTransactionSize.INPUT_WEIGHT) * inputCount.coerceAtLeast(1)

    return when (sendAmount) {
      // BDK sends everything through a drain output, which it prices like change.
      BitcoinTransactionSendAmount.SendAll -> BitcoinMoney.sats(
        feeForWeight(satsPerKwu, MultisigTransactionSize.TRANSACTION_OVERHEAD_WEIGHT) +
          inputsFee +
          feeForWeight(satsPerKwu, MultisigTransactionSize.RECIPIENT_OUTPUT_VBYTES * 4)
      )
      is BitcoinTransactionSendAmount.ExactAmount -> {
        val withoutChange = feeForWeight(
          satsPerKwu,
          MultisigTransactionSize.TRANSACTION_OVERHEAD_WEIGHT +
            MultisigTransactionSize.RECIPIENT_OUTPUT_VBYTES * 4
        ) + inputsFee
        val leftover = selectedAmount.fractionalUnitValue.longValue() -
          sendAmount.money.fractionalUnitValue.longValue() - withoutChange
        val changeFee =
          feeForWeight(satsPerKwu, MultisigTransactionSize.CHANGE_OUTPUT_VBYTES * 4)
        when {
          // Not enough to send yet: report the smallest fee that could work.
          leftover < 0 -> BitcoinMoney.sats(withoutChange)
          leftover - changeFee >= MultisigTransactionSize.P2WSH_DUST_LIMIT_SATS ->
            BitcoinMoney.sats(withoutChange + changeFee)
          // The leftover is dust, so it goes to the miner instead of a change output.
          else -> BitcoinMoney.sats(withoutChange + leftover)
        }
      }
    }
  }

  /** BDK's `FeeRate * Weight`, which rounds up to the next sat. */
  private fun feeForWeight(
    satsPerKwu: Long,
    weight: Int,
  ): Long = (satsPerKwu * weight + 999) / 1_000
}

/**
 * [UtxoSelectionCalculator.calculate] with the fee estimated from the selection at [feeRate]
 * instead of a fixed fee, so adding coins raises the fee the selection has to cover.
 *
 * @param feeRate the rate for the customer's chosen arrival time, or `null` when there's no
 * estimate. A rate that isn't positive and finite counts as no estimate, since the transaction
 * builder rejects it.
 */
fun UtxoSelectionCalculator.calculateAtFeeRate(
  utxos: Iterable<SelectableUtxo>,
  selectedOutPoints: Set<BdkOutPoint>,
  sendAmount: BitcoinTransactionSendAmount,
  feeRate: FeeRate?,
): UtxoSelectionState {
  val selectedUtxos = utxos.filter { it.outPoint in selectedOutPoints && it.isSelectable }
  val usableFeeRate = feeRate?.takeIf { it.satsPerVByte.isFinite() && it.satsPerVByte > 0f }
  val estimatedFee = usableFeeRate?.let {
    ManualSelectionFee.estimate(
      inputCount = selectedUtxos.size,
      selectedAmount = selectedUtxos.fold(BitcoinMoney.zero()) { total, utxo -> total + utxo.amount },
      sendAmount = sendAmount,
      feeRate = it
    )
  }
  return calculate(
    utxos = utxos,
    selectedOutPoints = selectedOutPoints,
    sendAmount = sendAmount,
    estimatedFee = estimatedFee
  )
}
