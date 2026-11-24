package build.wallet.statemachine.send.choosecoins

import app.cash.turbine.plusAssign
import bitkey.account.AccountConfigServiceFake
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.OutputAddressDecoderFake
import build.wallet.bitcoin.blockchain.BitcoinBlockchainMock
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.CoinControlGateFake
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.metadata.UtxoMetadataServiceFake
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionFake
import build.wallet.bitcoin.transactions.BitcoinTransactionReceive
import build.wallet.bitcoin.transactions.BitcoinTransactionSend
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.coroutines.turbine.awaitNoEvents
import build.wallet.coroutines.turbine.turbines
import build.wallet.money.BitcoinMoney
import build.wallet.money.currency.USD
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryFake
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.exchange.ExchangeRateServiceFake
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.coincontrol.CoinRowModel
import build.wallet.statemachine.coincontrol.detail.CoinDetailUiProps
import build.wallet.statemachine.coincontrol.detail.CoinDetailUiStateMachine
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.root.ChainTipRefreshInterval
import build.wallet.statemachine.send.choosecoins.ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_LOAD_ERROR
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilBodyMock
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.statemachine.ui.clickSecondaryButton
import build.wallet.time.DateTimeFormatterMock
import build.wallet.time.TimeZoneProviderMock
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first

class ChooseCoinsUiStateMachineImplTests : FunSpec({
  val utxoMetadataService = UtxoMetadataServiceFake()
  val coinControlGate = CoinControlGateFake()
  val bitcoinBlockchain = BitcoinBlockchainMock(turbines::create)
  val outputAddressDecoder = OutputAddressDecoderFake()
  val currencyConverter = CurrencyConverterFake()
  val stateMachine = ChooseCoinsUiStateMachineImpl(
    utxoMetadataService = utxoMetadataService,
    coinControlGate = coinControlGate,
    moneyDisplayFormatter = MoneyDisplayFormatterFake,
    dateTimeFormatter = DateTimeFormatterMock(),
    timeZoneProvider = TimeZoneProviderMock(),
    accountConfigService = AccountConfigServiceFake(),
    outputAddressDecoder = outputAddressDecoder,
    exchangeRateService = ExchangeRateServiceFake(),
    fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryFake(USD),
    currencyConverter = currencyConverter,
    bitcoinBlockchain = bitcoinBlockchain,
    chainTipRefreshInterval = ChainTipRefreshInterval(10.milliseconds),
    coinDetailUiStateMachine = object : CoinDetailUiStateMachine,
      ScreenStateMachineMock<CoinDetailUiProps>("coin-detail") {}
  )

  val onBackCalls = turbines.create<Unit>("on back calls")
  val onCoinsChosenCalls = turbines.create<Set<BdkOutPoint>>("on coins chosen calls")
  val onUseAutomaticCalls = turbines.create<Unit>("on use automatic calls")

  val props = ChooseCoinsUiProps(
    sendAmount = ExactAmount(BitcoinMoney.sats(35_000)),
    feeRate = FeeRate(satsPerVByte = 10f),
    currentSelection = emptySet(),
    onBack = { onBackCalls += Unit },
    onCoinsChosen = { onCoinsChosenCalls += it },
    onUseAutomatic = { onUseAutomaticCalls += Unit }
  )

  /**
   * Waits until the screen has applied a failed tip read. The state machine applies each read
   * before it starts the next one, so a second read means the first was applied.
   */
  suspend fun awaitFailedTipRead() {
    bitcoinBlockchain.latestBlockHeightReadCount.first { it >= 2 }
  }

  beforeTest {
    utxoMetadataService.reset()
    bitcoinBlockchain.reset()
    bitcoinBlockchain.latestBlockHeight = Ok(CHAIN_TIP_HEIGHT)
    outputAddressDecoder.reset()
    currencyConverter.reset()
    currencyConverter.conversionRate = 100_000.0
    listOf(savings, small, frozen, change).forEach { coin ->
      outputAddressDecoder.addresses[coin.txOut.scriptPubkey.rawOutputScript] = addressOf(coin)
    }
    coinControlGate.reset()
    utxoMetadataService.utxos.value = listOf(savings, small, frozen, change, pending)
    utxoMetadataService.transactions.value =
      listOf(confirmedTransaction, sendTransaction, BitcoinTransactionFake)
    utxoMetadataService.setFrozen(setOf(frozen.outPoint.toWalletUtxoOutPoint()), isFrozen = true)
  }

  test("shows every coin with its address, labels, and state, choosable coins first") {
    val savingsLabel = utxoMetadataService.createLabel("Savings").value
    val nonKycLabel = utxoMetadataService.createLabel("Non-KYC").value
    utxoMetadataService.setLabels(
      outPoint = savings.outPoint.toWalletUtxoOutPoint(),
      labelIds = setOf(savingsLabel.id, nonKycLabel.id)
    )

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel>()
      awaitBody<ChooseCoinsBodyModel> {
        coins.map { it.id }
          .shouldContainExactly(savings.id, small.id, change.id, pending.id, frozen.id)
        coins.map { it.amountText }
          .shouldContainExactly("$30.00", "$10.00", "$5.00", "$50.00", "$20.00")
        coins.map { it.secondaryAmountText }
          .shouldContainExactly("₿30,000", "₿10,000", "₿5,000", "₿50,000", "₿20,000")
        coins.map { it.titleText }.shouldContainExactly(
          "bc1q...cc00",
          "bc1q...cc02",
          "bc1q...dd01",
          // Without an address, a coin is titled by its transaction and output.
          "${pending.outPoint.txid.take(4)}...${pending.outPoint.txid.takeLast(4)}:0",
          "bc1q...cc01"
        )
        coins.map { it.labelNames }.shouldContainExactly(
          listOf("Savings", "Non-KYC"),
          emptyList(),
          emptyList(),
          emptyList(),
          emptyList()
        )
        coins.map { it.detailText }
          .shouldContainExactly("date-time", "date-time", "date-time", "Pending", "date-time")
        coins.map { it.isFrozen }.shouldContainExactly(false, false, false, false, true)
        coins.map { it.selection?.isEnabled }.shouldContainExactly(true, true, true, true, false)
        coins.map { it.selection?.isSelected }
          .shouldContainExactly(false, false, false, false, false)
        // With nothing selected, the target and fee assume one input: 1,575 sats at 10 sat/vB.
        summary.selectedText.shouldBe("₿0 of ₿36,575")
        summary.feeText.shouldBe("₿1,575")
        summary.balanceText.shouldBeNull()
        canFinish.shouldBeFalse()
      }
    }
  }

  test("amounts are in bitcoin when there's no exchange rate") {
    currencyConverter.conversionRate = null

    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).amountText.shouldBe("₿30,000")
        coin(savings).secondaryAmountText.shouldBeNull()
      }
    }
  }

  test("pending coins can be selected, as automatic selection spends them too") {
    utxoMetadataService.utxos.value = listOf(pending)

    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(pending).detailText.shouldBe("Pending")
        coin(pending).selection.shouldNotBeNull().run {
          isEnabled.shouldBeTrue()
          onToggle()
        }
      }
      awaitBody<ChooseCoinsBodyModel> {
        coin(pending).selection?.isSelected.shouldBe(true)
        canFinish.shouldBeTrue()
        clickPrimaryButton()
      }
    }

    onCoinsChosenCalls.awaitItem().shouldContainExactly(pending.outPoint)
  }

  test("selecting and deselecting a coin updates the selection") {
    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).selection.shouldNotBeNull().onToggle()
      }
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).selection?.isSelected.shouldBe(true)
        summary.selectedCountText.shouldBe("1 coin")
        summary.selectedText.shouldBe("₿30,000 of ₿36,575")
        coin(savings).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        coin(savings).selection?.isSelected.shouldBe(false)
        summary.selectedCountText.shouldBe("0 coins")
        summary.selectedText.shouldBe("₿0 of ₿36,575")
      }
    }
  }

  test("frozen coins can't be selected") {
    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(frozen).selection.shouldNotBeNull().run {
          isEnabled.shouldBeFalse()
          onToggle()
        }
        coin(small).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        coin(frozen).selection?.isSelected.shouldBe(false)
        coin(small).selection?.isSelected.shouldBe(true)
        summary.selectedCountText.shouldBe("1 coin")
      }
    }
  }

  test("two toggles from the same screen both apply") {
    stateMachine.test(props.copy(currentSelection = setOf(savings.outPoint, small.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        summary.selectedCountText.shouldBe("2 coins")
        // Both taps land before the screen updates, so they share one rendered selection.
        coin(savings).selection.shouldNotBeNull().onToggle()
        coin(small).selection.shouldNotBeNull().onToggle()
      }
      awaitUntilBody<ChooseCoinsBodyModel>(
        matching = { body -> body.coins.none { it.selection?.isSelected == true } }
      ) {
        summary.selectedCountText.shouldBe("0 coins")
      }
    }
  }

  test("frozen coins in the current selection are dropped") {
    stateMachine.test(
      props.copy(currentSelection = setOf(savings.outPoint, frozen.outPoint))
    ) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coins.filter { it.selection?.isSelected == true }.map { it.id }
          .shouldContainExactly(savings.id)
        summary.selectedCountText.shouldBe("1 coin")
        summary.selectedText.shouldBe("₿30,000 of ₿36,575")
      }
    }
  }

  test("immature coinbase coins are listed but can't be selected") {
    utxoMetadataService.utxos.value = listOf(immatureCoinbase, matureCoinbase)

    stateMachine.test(props) {
      // The first screen comes before the tip is read, when no coinbase coin can be chosen.
      awaitUntilBody<ChooseCoinsBodyModel>(
        matching = { it.coin(matureCoinbase).selection?.isEnabled == true }
      ) {
        coins.map { it.id }.shouldContainExactly(matureCoinbase.id, immatureCoinbase.id)
        coin(matureCoinbase).selection?.isEnabled.shouldBe(true)
        coin(immatureCoinbase).selection.shouldNotBeNull().run {
          isEnabled.shouldBeFalse()
          onToggle()
        }
        coin(matureCoinbase).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        coin(immatureCoinbase).selection?.isSelected.shouldBe(false)
        coin(matureCoinbase).selection?.isSelected.shouldBe(true)
        summary.selectedCountText.shouldBe("1 coin")
      }
    }
  }

  test("immature coinbase coins in the current selection are dropped") {
    utxoMetadataService.utxos.value = listOf(savings, immatureCoinbase)

    stateMachine.test(
      props.copy(currentSelection = setOf(savings.outPoint, immatureCoinbase.outPoint))
    ) {
      // Coinbase coins stay selected until the tip is read.
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(immatureCoinbase).selection?.isSelected.shouldBe(true)
      }
      awaitUntilBody<ChooseCoinsBodyModel> {
        coins.filter { it.selection?.isSelected == true }.map { it.id }
          .shouldContainExactly(savings.id)
        summary.selectedCountText.shouldBe("1 coin")
      }
    }
  }

  test("coinbase coins can't be selected when the chain tip can't be read") {
    bitcoinBlockchain.latestBlockHeight = Err(BdkError.Generic(null, null))
    utxoMetadataService.utxos.value = listOf(savings, matureCoinbase)

    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).selection?.isEnabled.shouldBe(true)
        coin(matureCoinbase).selection?.isEnabled.shouldBe(false)
      }
      awaitFailedTipRead()
      // The failed read leaves the tip unknown, so the screen stays the same.
      awaitNoEvents()
    }
  }

  test("done without changes hands back automatic selection's coins, pending ones included") {
    stateMachine.test(props.copy(currentSelection = setOf(savings.outPoint, pending.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coins.filter { it.selection?.isSelected == true }.map { it.id }
          .shouldContainExactlyInAnyOrder(savings.id, pending.id)
        clickPrimaryButton()
      }
    }

    onCoinsChosenCalls.awaitItem()
      .shouldContainExactlyInAnyOrder(savings.outPoint, pending.outPoint)
  }

  test("coins are shown while the chain tip is still loading") {
    val gate = CompletableDeferred<Unit>()
    bitcoinBlockchain.latestBlockHeightGate = gate
    utxoMetadataService.utxos.value = listOf(savings, matureCoinbase)

    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).selection?.isEnabled.shouldBe(true)
        coin(matureCoinbase).selection?.isEnabled.shouldBe(false)
      }
      gate.complete(Unit)
      awaitUntilBody<ChooseCoinsBodyModel>(
        matching = { it.coin(matureCoinbase).selection?.isEnabled == true }
      )
    }
  }

  test("a mature coinbase coin in the current selection stays selected while the tip loads") {
    val gate = CompletableDeferred<Unit>()
    bitcoinBlockchain.latestBlockHeightGate = gate
    utxoMetadataService.utxos.value = listOf(savings, matureCoinbase)

    stateMachine.test(props.copy(currentSelection = setOf(matureCoinbase.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(matureCoinbase).selection?.isSelected.shouldBe(true)
      }
      gate.complete(Unit)
      awaitUntilBody<ChooseCoinsBodyModel>(
        matching = { it.coin(matureCoinbase).selection?.isEnabled == true }
      ) {
        coin(matureCoinbase).selection?.isSelected.shouldBe(true)
      }
    }
  }

  test("a mature coinbase coin in the current selection stays selected when the first tip read fails") {
    bitcoinBlockchain.latestBlockHeight = Err(BdkError.Generic(null, null))
    utxoMetadataService.utxos.value = listOf(savings, matureCoinbase)

    stateMachine.test(props.copy(currentSelection = setOf(matureCoinbase.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(matureCoinbase).selection?.isSelected.shouldBe(true)
      }
      awaitFailedTipRead()
      bitcoinBlockchain.latestBlockHeight = Ok(CHAIN_TIP_HEIGHT)
      awaitUntilBody<ChooseCoinsBodyModel>(
        matching = { it.coin(matureCoinbase).selection?.isEnabled == true }
      ) {
        coin(matureCoinbase).selection?.isSelected.shouldBe(true)
      }
    }
  }

  test("coinbase coins sort as choosable until the tip shows they're immature") {
    val gate = CompletableDeferred<Unit>()
    bitcoinBlockchain.latestBlockHeightGate = gate
    utxoMetadataService.utxos.value = listOf(savings, frozen, matureCoinbase, immatureCoinbase)

    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coins.map { it.id }.shouldContainExactly(
          immatureCoinbase.id,
          savings.id,
          matureCoinbase.id,
          frozen.id
        )
      }
      gate.complete(Unit)
      // The mature coin keeps its place. Only the immature one moves down.
      awaitUntilBody<ChooseCoinsBodyModel>(
        matching = { it.coin(matureCoinbase).selection?.isEnabled == true }
      ) {
        coins.map { it.id }.shouldContainExactly(
          savings.id,
          matureCoinbase.id,
          immatureCoinbase.id,
          frozen.id
        )
      }
    }
  }

  test("a coinbase coin kept while the tip loads can be deselected but not selected again") {
    val gate = CompletableDeferred<Unit>()
    bitcoinBlockchain.latestBlockHeightGate = gate
    utxoMetadataService.utxos.value = listOf(savings, matureCoinbase)

    stateMachine.test(props.copy(currentSelection = setOf(matureCoinbase.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(matureCoinbase).selection.shouldNotBeNull().run {
          isSelected.shouldBeTrue()
          isEnabled.shouldBeTrue()
          onToggle()
        }
      }
      awaitBody<ChooseCoinsBodyModel> {
        coin(matureCoinbase).selection.shouldNotBeNull().run {
          isSelected.shouldBeFalse()
          isEnabled.shouldBeFalse()
          onToggle()
        }
        coin(savings).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        coin(matureCoinbase).selection?.isSelected.shouldBe(false)
        coin(savings).selection?.isSelected.shouldBe(true)
        summary.selectedCountText.shouldBe("1 coin")
      }
    }
  }

  test("a failed tip read is retried while the coins stay the same") {
    bitcoinBlockchain.latestBlockHeight = Err(BdkError.Generic(null, null))
    utxoMetadataService.utxos.value = listOf(savings, matureCoinbase)

    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(matureCoinbase).selection?.isEnabled.shouldBe(false)
      }
      awaitFailedTipRead()
      bitcoinBlockchain.latestBlockHeight = Ok(CHAIN_TIP_HEIGHT)
      awaitUntilBody<ChooseCoinsBodyModel>(
        matching = { it.coin(matureCoinbase).selection?.isEnabled == true }
      )
    }
  }

  test("a coin frozen after it was selected leaves the selection") {
    stateMachine.test(props.copy(currentSelection = setOf(savings.outPoint, small.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        summary.selectedCountText.shouldBe("2 coins")
      }

      utxoMetadataService.setFrozen(setOf(savings.outPoint.toWalletUtxoOutPoint()), isFrozen = true)

      awaitBody<ChooseCoinsBodyModel> {
        coin(savings).isFrozen.shouldBeTrue()
        coin(savings).selection?.isSelected.shouldBe(false)
        summary.selectedCountText.shouldBe("1 coin")
        summary.selectedText.shouldBe("₿10,000 of ₿36,575")
      }
    }
  }

  test("a coin's details open from its row, and back returns to the list as it was") {
    stateMachine.test(props.copy(currentSelection = setOf(savings.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).onShowDetails.shouldNotBeNull().invoke()
      }
      awaitUntilBodyMock<CoinDetailUiProps>("coin-detail") {
        outPoint.shouldBe(savings.outPoint.toWalletUtxoOutPoint())
        onBack()
      }
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).selection?.isSelected.shouldBe(true)
        summary.selectedCountText.shouldBe("1 coin")
      }
    }
  }

  test("a locked coin's details open from its row") {
    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(frozen).onShowDetails.shouldNotBeNull().invoke()
      }
      awaitUntilBodyMock<CoinDetailUiProps>("coin-detail") {
        outPoint.shouldBe(frozen.outPoint.toWalletUtxoOutPoint())
      }
    }
  }

  test("a coin locked from its details shows as locked and deselected back in the list") {
    stateMachine.test(props.copy(currentSelection = setOf(savings.outPoint, small.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).onShowDetails.shouldNotBeNull().invoke()
      }
      val detailProps = awaitUntilBodyMock<CoinDetailUiProps>("coin-detail") {}

      utxoMetadataService.setFrozen(setOf(detailProps.outPoint), isFrozen = true)
      detailProps.onBack()

      awaitUntilBody<ChooseCoinsBodyModel>(matching = { it.coin(savings).isFrozen }) {
        coin(savings).isFrozen.shouldBeTrue()
        coin(savings).selection?.isSelected.shouldBe(false)
        summary.selectedCountText.shouldBe("1 coin")
      }
    }
  }

  test("open details close themselves when coin control is disabled, then the list leaves") {
    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).onShowDetails.shouldNotBeNull().invoke()
      }
      val detailProps = awaitUntilBodyMock<CoinDetailUiProps>("coin-detail") {}

      // The details stay, so they can finish a save before closing.
      coinControlGate.on.value = false
      onBackCalls.expectNoEvents()

      detailProps.onBack()
      awaitUntilBody<LoadingSuccessBodyModel>()
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a coin that left the selection when frozen stays deselected once unfrozen") {
    stateMachine.test(props.copy(currentSelection = setOf(savings.outPoint, small.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        summary.selectedCountText.shouldBe("2 coins")
      }

      utxoMetadataService.setFrozen(setOf(savings.outPoint.toWalletUtxoOutPoint()), isFrozen = true)
      awaitBody<ChooseCoinsBodyModel> {
        coin(savings).isFrozen.shouldBeTrue()
      }

      utxoMetadataService.setFrozen(setOf(savings.outPoint.toWalletUtxoOutPoint()), isFrozen = false)
      awaitBody<ChooseCoinsBodyModel> {
        coin(savings).isFrozen.shouldBeFalse()
        coin(savings).selection.shouldNotBeNull().run {
          isEnabled.shouldBeTrue()
          isSelected.shouldBeFalse()
        }
        summary.selectedCountText.shouldBe("1 coin")
      }
    }
  }

  test("a pending coin in the current selection stays selected once it confirms") {
    stateMachine.test(props.copy(currentSelection = setOf(pending.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(pending).detailText.shouldBe("Pending")
        summary.selectedCountText.shouldBe("1 coin")
      }

      utxoMetadataService.transactions.value = listOf(
        confirmedTransaction,
        sendTransaction,
        BitcoinTransactionFake.copy(confirmationStatus = confirmedTransaction.confirmationStatus)
      )
      awaitBody<ChooseCoinsBodyModel> {
        coin(pending).detailText.shouldBe("date-time")
        coin(pending).selection?.isSelected.shouldBe(true)
        summary.selectedCountText.shouldBe("1 coin")
      }
    }
  }

  test("can't finish until the selection covers the amount and its fee") {
    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(small).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeFalse()
        summary.selectedText.shouldBe("₿10,000 of ₿36,575")
        summary.balanceText.shouldBe("₿26,575 more needed")
        summary.warningText.shouldBeNull()
        coin(savings).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        // Two inputs plus a change output: 530 + 2 × 1,045 + 430 sats.
        canFinish.shouldBeTrue()
        summary.feeText.shouldBe("₿3,050")
        summary.selectedText.shouldBe("₿40,000 of ₿38,050")
        summary.balanceText.shouldBe("₿1,950 change")
        summary.warningText.shouldBeNull()
      }
    }
  }

  test("can't finish with coins that turned out not to fund the send until the selection changes") {
    val rejected = setOf(savings.outPoint, small.outPoint)

    stateMachine.test(props.copy(currentSelection = rejected, insufficientSelection = rejected)) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeFalse()
        summary.warningText.shouldBe(
          "These coins don't cover the amount plus the network fee. Choose more coins, or use Auto select."
        )
        // A tap that gets past the disabled button still doesn't hand the rejected coins back.
        onDone()
        coin(change).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeTrue()
        summary.warningText.shouldBeNull()
      }
    }
  }

  test("each added coin raises the fee the selection has to cover") {
    // 40,000 covers 37,500 plus a one-input fee (1,575), but not the two-input fee (2,620).
    stateMachine.test(
      props.copy(
        sendAmount = ExactAmount(BitcoinMoney.sats(37_500)),
        currentSelection = setOf(savings.outPoint, small.outPoint)
      )
    ) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeFalse()
        summary.feeText.shouldBe("₿2,620")
        summary.selectedText.shouldBe("₿40,000 of ₿40,120")
        summary.balanceText.shouldBe("₿120 more needed")
      }
    }
  }

  test("can't finish without a fee rate") {
    stateMachine.test(
      props.copy(feeRate = null, currentSelection = setOf(savings.outPoint, small.outPoint))
    ) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeFalse()
        summary.selectedText.shouldBe("₿40,000")
        summary.feeText.shouldBeNull()
        summary.warningText.shouldBe("Network fees are unavailable right now.")
      }
    }
  }

  test("sending everything only needs the selection to cover the fee") {
    stateMachine.test(props.copy(sendAmount = SendAll, currentSelection = setOf(small.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeTrue()
        summary.selectedText.shouldBe("₿10,000")
        summary.feeText.shouldBe("₿1,575")
        summary.balanceText.shouldBeNull()
      }
    }
  }

  test("done hands back the chosen coins") {
    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        coin(savings).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        coin(small).selection.shouldNotBeNull().onToggle()
      }
      awaitBody<ChooseCoinsBodyModel> {
        clickPrimaryButton()
      }
    }

    onCoinsChosenCalls.awaitItem().shouldContainExactlyInAnyOrder(savings.outPoint, small.outPoint)
  }

  test("done hands back the selection as it is when tapped") {
    stateMachine.test(
      props.copy(currentSelection = setOf(savings.outPoint, small.outPoint, change.outPoint))
    ) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeTrue()
        // Done lands before the screen shows the deselection.
        coin(change).selection.shouldNotBeNull().onToggle()
        clickPrimaryButton()
      }
    }

    onCoinsChosenCalls.awaitItem().shouldContainExactlyInAnyOrder(savings.outPoint, small.outPoint)
  }

  test("done does nothing when the latest selection no longer covers the transfer") {
    stateMachine.test(props.copy(currentSelection = setOf(savings.outPoint, small.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeTrue()
        // Done lands before the screen shows that 30,000 sats falls short.
        coin(small).selection.shouldNotBeNull().onToggle()
        clickPrimaryButton()
      }
      awaitUntilBody<ChooseCoinsBodyModel> {
        canFinish.shouldBeFalse()
      }
    }
  }

  test("use automatic goes back to automatic coin selection") {
    stateMachine.test(props.copy(currentSelection = setOf(savings.outPoint))) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        clickSecondaryButton()
      }
    }

    onUseAutomaticCalls.awaitItem()
  }

  test("back leaves the screen") {
    stateMachine.test(props) {
      awaitUntilBody<ChooseCoinsBodyModel> {
        onBack()
      }
    }

    onBackCalls.awaitItem()
  }

  test("shows an error when coins can't load") {
    utxoMetadataService.readError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine.test(props) {
      awaitUntilBody<FormBodyModel>(SEND_CHOOSE_COINS_LOAD_ERROR) {
        clickPrimaryButton()
      }
    }

    onBackCalls.awaitItem()
  }

  test("leaves the screen when coin control is off, as with the Settings switch off") {
    coinControlGate.on.value = false

    stateMachine.test(props) {
      awaitUntilBody<LoadingSuccessBodyModel>()
      // Leaving runs from an effect, so it's awaited while the screen is still composed.
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }
})

private val confirmedTransaction = BitcoinTransactionReceive.copy(id = "c".repeat(64))

private val savings = utxo(txid = confirmedTransaction.id, vout = 0u, sats = 30_000u)
private val frozen = utxo(txid = confirmedTransaction.id, vout = 1u, sats = 20_000u)
private val small = utxo(txid = confirmedTransaction.id, vout = 2u, sats = 10_000u)
private val sendTransaction = BitcoinTransactionSend.copy(id = "d".repeat(64))

private val change = utxo(txid = sendTransaction.id, vout = 1u, sats = 5_000u)
private val pending = utxo(txid = BitcoinTransactionFake.id, vout = 0u, sats = 50_000u)

private const val CHAIN_TIP_HEIGHT = 1_000L

// A coinbase output needs 100 confirmations: at the tip this one has 99, the other has 100.
private val immatureCoinbase = utxo(txid = confirmedTransaction.id, vout = 3u, sats = 40_000u)
  .copy(isCoinbase = true, confirmationHeight = CHAIN_TIP_HEIGHT - 98)
private val matureCoinbase = utxo(txid = confirmedTransaction.id, vout = 4u, sats = 15_000u)
  .copy(isCoinbase = true, confirmationHeight = CHAIN_TIP_HEIGHT - 99)

private val BdkUtxo.id: String get() = "${outPoint.txid}:${outPoint.vout}"

/** A distinct address per coin, ending in its txid's first two characters and its vout. */
private fun addressOf(utxo: BdkUtxo): BitcoinAddress {
  val suffix = utxo.outPoint.txid.take(2) + utxo.outPoint.vout.toString().padStart(2, '0')
  return BitcoinAddress("bc1q${"0".repeat(36)}$suffix")
}

private fun ChooseCoinsBodyModel.coin(utxo: BdkUtxo): CoinRowModel = coins.single { it.id == utxo.id }

private fun utxo(
  txid: String,
  vout: UInt,
  sats: ULong,
) = BdkUtxo(
  outPoint = BdkOutPoint(txid = txid, vout = vout),
  // A distinct script per coin, so each coin decodes to its own address.
  txOut = BdkTxOut(
    value = sats,
    scriptPubkey = BdkScriptMock(
      rawOutputScript = "$txid:$vout".encodeToByteArray().map { it.toUByte() }
    )
  ),
  isSpent = false
)
