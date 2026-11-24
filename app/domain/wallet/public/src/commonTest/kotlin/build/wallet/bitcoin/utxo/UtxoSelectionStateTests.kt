package build.wallet.bitcoin.utxo

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.utxo.UtxoSelectionConfirmationStatus.Confirmed
import build.wallet.bitcoin.utxo.UtxoSelectionConfirmationStatus.Unconfirmed
import build.wallet.bitcoin.utxo.UtxoSelectionEligibilityReason.AlreadySpent
import build.wallet.bitcoin.utxo.UtxoSelectionEligibilityReason.Frozen
import build.wallet.bitcoin.utxo.UtxoSelectionEligibilityReason.ImmatureCoinbase
import build.wallet.bitcoin.utxo.UtxoSelectionInvalidReason.BelowTarget
import build.wallet.bitcoin.utxo.UtxoSelectionInvalidReason.CannotEstimateFee
import build.wallet.bitcoin.utxo.UtxoSelectionInvalidReason.ContainsIneligibleUtxos
import build.wallet.bitcoin.utxo.UtxoSelectionInvalidReason.ContainsUnavailableUtxos
import build.wallet.bitcoin.utxo.UtxoSelectionInvalidReason.NoUtxosSelected
import build.wallet.money.BitcoinMoney.Companion.sats
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class UtxoSelectionStateTests : FunSpec({
  test("exact amount send tracks required amount, shortfall, and estimated change") {
    val first = selectableUtxo(id = "first", sats = 100)
    val second = selectableUtxo(id = "second", sats = 50)

    val enough = UtxoSelectionCalculator.calculate(
      utxos = listOf(first, second),
      selectedOutPoints = setOf(first.outPoint, second.outPoint),
      sendAmount = ExactAmount(sats(120)),
      estimatedFee = sats(10)
    )

    enough.selectedAmount.shouldBe(sats(150))
    enough.requiredAmount.shouldBe(sats(130))
    enough.shortfall.shouldBe(sats(0))
    enough.estimatedChange.shouldBe(sats(20))
    enough.invalidReasons.shouldBe(emptySet())
    enough.canProceed.shouldBeTrue()

    val notEnough = UtxoSelectionCalculator.calculate(
      utxos = listOf(first, second),
      selectedOutPoints = setOf(first.outPoint, second.outPoint),
      sendAmount = ExactAmount(sats(120)),
      estimatedFee = sats(40)
    )

    notEnough.requiredAmount.shouldBe(sats(160))
    notEnough.shortfall.shouldBe(sats(10))
    notEnough.estimatedChange.shouldBe(sats(0))
    notEnough.invalidReasons.shouldContainExactly(BelowTarget)
    notEnough.canProceed.shouldBeFalse()
  }

  test("send all requires selected spendable UTXOs without requiring target amount") {
    val first = selectableUtxo(id = "first", sats = 10_000)

    val selected = UtxoSelectionCalculator.calculate(
      utxos = listOf(first),
      selectedOutPoints = setOf(first.outPoint),
      sendAmount = SendAll,
      estimatedFee = sats(10)
    )

    selected.selectedAmount.shouldBe(sats(10_000))
    selected.requiredAmount.shouldBeNull()
    selected.shortfall.shouldBeNull()
    selected.estimatedChange.shouldBeNull()
    selected.invalidReasons.shouldBe(emptySet())
    selected.canProceed.shouldBeTrue()

    val empty = UtxoSelectionCalculator.calculate(
      utxos = listOf(first),
      selectedOutPoints = emptySet(),
      sendAmount = SendAll,
      estimatedFee = sats(10)
    )

    empty.invalidReasons.shouldContainExactly(NoUtxosSelected)
    empty.canProceed.shouldBeFalse()
  }

  test("exact amount selection requires fee estimate") {
    val first = selectableUtxo(id = "first", sats = 100)

    val state = UtxoSelectionCalculator.calculate(
      utxos = listOf(first),
      selectedOutPoints = setOf(first.outPoint),
      sendAmount = ExactAmount(sats(50)),
      estimatedFee = null
    )

    state.requiredAmount.shouldBeNull()
    state.invalidReasons.shouldContainExactly(CannotEstimateFee)
  }

  test("send all selection requires fee estimate") {
    val first = selectableUtxo(id = "first", sats = 100)

    val state = UtxoSelectionCalculator.calculate(
      utxos = listOf(first),
      selectedOutPoints = setOf(first.outPoint),
      sendAmount = SendAll,
      estimatedFee = null
    )

    state.invalidReasons.shouldContainExactly(CannotEstimateFee)
    state.canProceed.shouldBeFalse()
  }

  test("send all selection must be worth more than the estimated fee") {
    val first = selectableUtxo(id = "first", sats = 1_000)

    val belowFee = UtxoSelectionCalculator.calculate(
      utxos = listOf(first),
      selectedOutPoints = setOf(first.outPoint),
      sendAmount = SendAll,
      estimatedFee = sats(2_000)
    )

    belowFee.requiredAmount.shouldBeNull()
    belowFee.shortfall.shouldBeNull()
    belowFee.invalidReasons.shouldContainExactly(BelowTarget)
    belowFee.canProceed.shouldBeFalse()

    val equalToFee = UtxoSelectionCalculator.calculate(
      utxos = listOf(first),
      selectedOutPoints = setOf(first.outPoint),
      sendAmount = SendAll,
      estimatedFee = sats(1_000)
    )

    equalToFee.invalidReasons.shouldContainExactly(BelowTarget)
  }

  test("send all selection must leave an output above the recipient dust limit") {
    val first = selectableUtxo(id = "first", sats = 2_000)

    fun stateWithFee(fee: Long) =
      UtxoSelectionCalculator.calculate(
        utxos = listOf(first),
        selectedOutPoints = setOf(first.outPoint),
        sendAmount = SendAll,
        estimatedFee = sats(fee)
      )

    // 545 sats would be left to send, which BDK rejects as dust.
    stateWithFee(1_455).invalidReasons.shouldContainExactly(BelowTarget)
    // 546 sats isn't dust for any standard output.
    stateWithFee(1_454).canProceed.shouldBeTrue()
  }

  test("selected outpoints missing from the UTXO set are unavailable") {
    val available = selectableUtxo(id = "available", sats = 100)
    val missing = BdkOutPoint(txid = "missing", vout = 0u)

    val state = UtxoSelectionCalculator.calculate(
      utxos = listOf(available),
      selectedOutPoints = setOf(available.outPoint, missing),
      sendAmount = ExactAmount(sats(50)),
      estimatedFee = sats(5)
    )

    state.selectedOutPoints.shouldContainExactlyInAnyOrder(available.outPoint, missing)
    state.selectedCount.shouldBe(1)
    state.selectedAmount.shouldBe(sats(100))
    state.invalidReasons.shouldContainExactly(ContainsUnavailableUtxos)
    state.canProceed.shouldBeFalse()
  }

  test("spent UTXOs are not selectable") {
    val spent = selectableUtxo(
      id = "spent",
      sats = 100,
      isSpent = true
    )

    val state = UtxoSelectionCalculator.calculate(
      utxos = listOf(spent),
      selectedOutPoints = setOf(spent.outPoint),
      sendAmount = ExactAmount(sats(50)),
      estimatedFee = sats(5)
    )

    state.utxos.single().utxo.eligibilityReasons.shouldContainExactly(AlreadySpent)
    state.selectedAmount.shouldBe(sats(0))
    state.invalidReasons.shouldContainExactlyInAnyOrder(
      ContainsIneligibleUtxos,
      BelowTarget
    )
  }

  test("unconfirmed UTXOs are selectable, as automatic selection spends them too") {
    val unconfirmed = selectableUtxo(
      id = "unconfirmed",
      sats = 100,
      confirmationStatus = Unconfirmed
    )

    val state = UtxoSelectionCalculator.calculate(
      utxos = listOf(unconfirmed),
      selectedOutPoints = setOf(unconfirmed.outPoint),
      sendAmount = ExactAmount(sats(50)),
      estimatedFee = sats(5)
    )

    state.utxos.single().utxo.isSelectable.shouldBeTrue()
    state.selectedAmount.shouldBe(sats(100))
    state.canProceed.shouldBeTrue()
  }

  test("frozen UTXOs are not selectable") {
    val frozen = selectableUtxo(id = "frozen", sats = 100, isFrozen = true)

    val state = UtxoSelectionCalculator.calculate(
      utxos = listOf(frozen),
      selectedOutPoints = setOf(frozen.outPoint),
      sendAmount = ExactAmount(sats(50)),
      estimatedFee = sats(5)
    )

    frozen.isSelectable.shouldBeFalse()
    frozen.eligibilityReasons.shouldContainExactly(Frozen)
    state.selectedAmount.shouldBe(sats(0))
    state.invalidReasons.shouldContainExactlyInAnyOrder(ContainsIneligibleUtxos, BelowTarget)
  }

  test("selection toggles outpoints") {
    val first = selectableUtxo(id = "first", sats = 100)
    val second = selectableUtxo(id = "second", sats = 200)

    val state = UtxoSelectionCalculator.calculate(
      utxos = listOf(first, second),
      selectedOutPoints = setOf(first.outPoint),
      sendAmount = SendAll,
      estimatedFee = sats(1)
    )

    state.toggledSelection(first.outPoint).shouldBe(emptySet())
    state.toggledSelection(second.outPoint).shouldContainExactlyInAnyOrder(
      first.outPoint,
      second.outPoint
    )
  }

  test("utxos convert to selectable rows with confirmation status") {
    val confirmed = bdkUtxo(id = "confirmed", sats = 100)
    val unconfirmed = bdkUtxo(id = "unconfirmed", sats = 200)

    val rows = Utxos(
      confirmed = setOf(confirmed),
      unconfirmed = setOf(unconfirmed)
    ).toSelectableUtxos(chainTipHeight = 1_000)

    rows.single { it.outPoint == confirmed.outPoint }.confirmationStatus.shouldBe(Confirmed)
    rows.single { it.outPoint == unconfirmed.outPoint }.confirmationStatus.shouldBe(Unconfirmed)
  }

  test("immature coinbase UTXOs are not selectable") {
    val immature = selectableUtxo(id = "immature", sats = 100, isImmatureCoinbase = true)

    immature.eligibilityReasons.shouldContainExactly(ImmatureCoinbase)
    immature.isSelectable.shouldBeFalse()

    val state = UtxoSelectionCalculator.calculate(
      utxos = listOf(immature),
      selectedOutPoints = setOf(immature.outPoint),
      sendAmount = SendAll,
      estimatedFee = sats(10)
    )

    state.selectedCount.shouldBe(1)
    state.spendableSelectedCount.shouldBe(0)
    state.selectedAmount.shouldBe(sats(0))
    state.invalidReasons.shouldContainExactlyInAnyOrder(ContainsIneligibleUtxos, BelowTarget)
    state.canProceed.shouldBeFalse()
  }

  test("utxos convert to selectable rows with coinbase maturity at the chain tip") {
    val regular = bdkUtxo(id = "regular", sats = 100)
    val maturing = bdkUtxo(id = "maturing", sats = 100, isCoinbase = true, confirmationHeight = 700)
    val mature = bdkUtxo(id = "mature", sats = 100, isCoinbase = true, confirmationHeight = 600)
    val utxos = Utxos(
      confirmed = setOf(regular, maturing, mature),
      unconfirmed = emptySet()
    )

    val rows = utxos.toSelectableUtxos(chainTipHeight = 798)
    rows.single { it.outPoint == regular.outPoint }.isSelectable.shouldBeTrue()
    rows.single { it.outPoint == maturing.outPoint }.eligibilityReasons
      .shouldContainExactly(ImmatureCoinbase)
    rows.single { it.outPoint == mature.outPoint }.isSelectable.shouldBeTrue()

    utxos.toSelectableUtxos(chainTipHeight = 799)
      .single { it.outPoint == maturing.outPoint }.isSelectable.shouldBeTrue()
  }
})

private fun selectableUtxo(
  id: String,
  sats: Long,
  confirmationStatus: UtxoSelectionConfirmationStatus = Confirmed,
  isSpent: Boolean = false,
  isFrozen: Boolean = false,
  isImmatureCoinbase: Boolean = false,
) = SelectableUtxo(
  outPoint = BdkOutPoint(txid = id, vout = 0u),
  amount = sats(sats),
  confirmationStatus = confirmationStatus,
  isSpent = isSpent,
  isFrozen = isFrozen,
  isImmatureCoinbase = isImmatureCoinbase
)

private fun bdkUtxo(
  id: String,
  sats: Long,
  isSpent: Boolean = false,
  isCoinbase: Boolean = false,
  confirmationHeight: Long? = null,
) = BdkUtxo(
  outPoint = BdkOutPoint(txid = id, vout = 0u),
  txOut = BdkTxOut(
    value = sats.toULong(),
    scriptPubkey = BdkScriptMock()
  ),
  isSpent = isSpent,
  isCoinbase = isCoinbase,
  confirmationHeight = confirmationHeight
)
