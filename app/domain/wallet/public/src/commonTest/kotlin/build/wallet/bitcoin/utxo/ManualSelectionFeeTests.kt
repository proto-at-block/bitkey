package build.wallet.bitcoin.utxo

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.utxo.UtxoSelectionInvalidReason.BelowTarget
import build.wallet.bitcoin.utxo.UtxoSelectionInvalidReason.CannotEstimateFee
import build.wallet.money.BitcoinMoney.Companion.sats
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * At 10 sat/vB (2,500 sat/kwu):
 * - an input (418 WU) costs 1,045 sats,
 * - the transaction overhead plus the recipient output (40 + 172 WU) costs 530 sats,
 * - a change output (172 WU) costs 430 sats.
 */
class ManualSelectionFeeTests : FunSpec({
  val tenSatsPerVByte = FeeRate(satsPerVByte = 10f)

  test("multisig input weight matches BDK's estimate for a 2-of-3 P2WSH input") {
    MultisigTransactionSize.INPUT_WEIGHT.shouldBe(418)
  }

  test("each selected coin adds an input to the fee") {
    fun feeFor(inputCount: Int) =
      ManualSelectionFee.estimate(
        inputCount = inputCount,
        selectedAmount = sats(100_000),
        sendAmount = ExactAmount(sats(10_000)),
        feeRate = tenSatsPerVByte
      )

    feeFor(inputCount = 1).shouldBe(sats(530 + 1_045 + 430))
    feeFor(inputCount = 2).shouldBe(sats(530 + 2 * 1_045 + 430))
    feeFor(inputCount = 3).shouldBe(sats(530 + 3 * 1_045 + 430))
  }

  test("a selection that falls short is charged the fee without change") {
    ManualSelectionFee.estimate(
      inputCount = 1,
      selectedAmount = sats(11_000),
      sendAmount = ExactAmount(sats(10_000)),
      feeRate = tenSatsPerVByte
    ).shouldBe(sats(1_575))
  }

  test("nothing selected is priced as one input") {
    ManualSelectionFee.estimate(
      inputCount = 0,
      selectedAmount = sats(0),
      sendAmount = ExactAmount(sats(10_000)),
      feeRate = tenSatsPerVByte
    ).shouldBe(sats(1_575))
  }

  test("change below the dust limit goes to the fee instead of a change output") {
    // 10,000 sent + 1,575 fee + 430 for a change output leaves 329 sats of change: dust.
    ManualSelectionFee.estimate(
      inputCount = 1,
      selectedAmount = sats(12_334),
      sendAmount = ExactAmount(sats(10_000)),
      feeRate = tenSatsPerVByte
    ).shouldBe(sats(2_334))

    // One more sat makes the change 330 sats, which isn't dust.
    ManualSelectionFee.estimate(
      inputCount = 1,
      selectedAmount = sats(12_335),
      sendAmount = ExactAmount(sats(10_000)),
      feeRate = tenSatsPerVByte
    ).shouldBe(sats(2_005))
  }

  test("sending everything has no change output") {
    fun feeFor(inputCount: Int) =
      ManualSelectionFee.estimate(
        inputCount = inputCount,
        selectedAmount = sats(100_000),
        sendAmount = SendAll,
        feeRate = tenSatsPerVByte
      )

    // Overhead (40 WU) and the drain output (172 WU) are priced separately, like BDK does.
    feeFor(inputCount = 1).shouldBe(sats(100 + 1_045 + 430))
    feeFor(inputCount = 3).shouldBe(sats(100 + 3 * 1_045 + 430))
  }

  test("each part of the fee rounds up separately, like BDK") {
    // 1.5 sat/vB is 375 sat/kwu: overhead plus recipient is 79.5 sats and each input 156.75.
    ManualSelectionFee.estimate(
      inputCount = 2,
      selectedAmount = sats(10_100),
      sendAmount = ExactAmount(sats(10_000)),
      feeRate = FeeRate(satsPerVByte = 1.5f)
    ).shouldBe(sats(80 + 2 * 157))
  }

  test("selection state covers the fee for the selected coins, not a fixed fee") {
    val large = selectableUtxo(id = "large", sats = 30_000)
    val small = selectableUtxo(id = "small", sats = 6_600)

    // A fixed one-input fee (1,575) would call 36,600 enough for 35,000. Two inputs cost 2,620.
    val state = UtxoSelectionCalculator.calculateAtFeeRate(
      utxos = listOf(large, small),
      selectedOutPoints = setOf(large.outPoint, small.outPoint),
      sendAmount = ExactAmount(sats(35_000)),
      feeRate = tenSatsPerVByte
    )

    state.estimatedFee.shouldBe(sats(2_620))
    state.requiredAmount.shouldBe(sats(37_620))
    state.shortfall.shouldBe(sats(1_020))
    state.invalidReasons.shouldContain(BelowTarget)
    state.canProceed.shouldBeFalse()
  }

  test("selection state reports change after the fee for a change output") {
    val large = selectableUtxo(id = "large", sats = 30_000)
    val small = selectableUtxo(id = "small", sats = 10_000)

    val state = UtxoSelectionCalculator.calculateAtFeeRate(
      utxos = listOf(large, small),
      selectedOutPoints = setOf(large.outPoint, small.outPoint),
      sendAmount = ExactAmount(sats(35_000)),
      feeRate = tenSatsPerVByte
    )

    state.estimatedFee.shouldBe(sats(3_050))
    state.estimatedChange.shouldBe(sats(1_950))
    state.shortfall.shouldBe(sats(0))
    state.canProceed.shouldBeTrue()
  }

  test("ineligible coins in the selection don't add inputs to the fee") {
    val large = selectableUtxo(id = "large", sats = 30_000)
    val frozen = selectableUtxo(id = "frozen", sats = 10_000, isFrozen = true)

    val state = UtxoSelectionCalculator.calculateAtFeeRate(
      utxos = listOf(large, frozen),
      selectedOutPoints = setOf(large.outPoint, frozen.outPoint),
      sendAmount = ExactAmount(sats(20_000)),
      feeRate = tenSatsPerVByte
    )

    state.estimatedFee.shouldBe(sats(2_005))
  }

  test("selection state can't proceed without a fee rate") {
    val large = selectableUtxo(id = "large", sats = 30_000)

    val state = UtxoSelectionCalculator.calculateAtFeeRate(
      utxos = listOf(large),
      selectedOutPoints = setOf(large.outPoint),
      sendAmount = ExactAmount(sats(20_000)),
      feeRate = null
    )

    state.estimatedFee.shouldBeNull()
    state.invalidReasons.shouldContain(CannotEstimateFee)
  }

  test("sending everything needs the selection to leave more than dust after the fee") {
    // One input sending everything costs 1,575 sats, so 2,120 leaves 545 sats: dust.
    fun stateFor(sats: Long): UtxoSelectionState {
      val coin = selectableUtxo(id = "coin", sats = sats)
      return UtxoSelectionCalculator.calculateAtFeeRate(
        utxos = listOf(coin),
        selectedOutPoints = setOf(coin.outPoint),
        sendAmount = SendAll,
        feeRate = tenSatsPerVByte
      )
    }

    stateFor(sats = 2_120).run {
      estimatedFee.shouldBe(sats(1_575))
      invalidReasons.shouldContain(BelowTarget)
      canProceed.shouldBeFalse()
    }
    stateFor(sats = 2_121).canProceed.shouldBeTrue()
  }

  test("selection state can't proceed with a fee rate that isn't positive and finite") {
    val large = selectableUtxo(id = "large", sats = 30_000)

    listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY).forEach { satsPerVByte ->
      val state = UtxoSelectionCalculator.calculateAtFeeRate(
        utxos = listOf(large),
        selectedOutPoints = setOf(large.outPoint),
        sendAmount = ExactAmount(sats(10_000)),
        feeRate = FeeRate(satsPerVByte = satsPerVByte)
      )

      state.estimatedFee.shouldBeNull()
      state.invalidReasons.shouldContain(CannotEstimateFee)
      state.canProceed.shouldBeFalse()
    }
  }
})

private fun selectableUtxo(
  id: String,
  sats: Long,
  isFrozen: Boolean = false,
) = SelectableUtxo(
  outPoint = BdkOutPoint(txid = id, vout = 0u),
  amount = sats(sats),
  confirmationStatus = UtxoSelectionConfirmationStatus.Confirmed,
  isSpent = false,
  isFrozen = isFrozen
)
