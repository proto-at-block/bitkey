package build.wallet.statemachine.send.choosecoins

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.SIXTY_MINUTES
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.THIRTY_MINUTES
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.bitcoin.transactions.TransactionPriorityPreferenceFake
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.compose.collections.emptyImmutableList
import build.wallet.coroutines.turbine.turbines
import build.wallet.logging.LogLevel
import build.wallet.logging.LogWriterMock
import build.wallet.logging.Logger
import build.wallet.money.BitcoinMoney
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryFake
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.core.test
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitUntilBody
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.collections.immutable.persistentMapOf

class SelectCoinsUiStateMachineImplTests : FunSpec({
  val sendCoinSelectionUiStateMachine =
    object : SendCoinSelectionUiStateMachine,
      ScreenStateMachineMock<SendCoinSelectionUiProps>("send-coin-selection") {}
  val spendingWallet = SpendingWalletMock(turbines::create)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock()
  val transactionPriorityPreference = TransactionPriorityPreferenceFake()
  val currencyConverter = CurrencyConverterFake()
  val fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryFake()

  val stateMachine = SelectCoinsUiStateMachineImpl(
    sendCoinSelectionUiStateMachine = sendCoinSelectionUiStateMachine,
    bitcoinWalletService = bitcoinWalletService,
    bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
    transactionPriorityPreference = transactionPriorityPreference,
    currencyConverter = currencyConverter,
    moneyDisplayFormatter = MoneyDisplayFormatterFake,
    fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository
  )

  val onBackCalls = turbines.create<Unit>("onBack")
  val onSelectionChangedCalls =
    turbines.create<Pair<Set<BdkOutPoint>, PsbtsForSendAmount?>>("onSelectionChanged")
  val onContinueCalls = turbines.create<Set<BdkTxIn>>("onContinue")
  val logWriter = LogWriterMock()

  val props = SelectCoinsUiProps(
    account = FullAccountMock,
    recipientAddress = someBitcoinAddress,
    sendAmount = ExactAmount(BitcoinMoney.sats(60_000)),
    exchangeRates = null,
    selectedOutPoints = emptySet(),
    preBuiltPsbts = null,
    onBack = { onBackCalls.add(Unit) },
    onSelectionChanged = { selectedOutPoints, preBuiltPsbts ->
      onSelectionChangedCalls.add(selectedOutPoints to preBuiltPsbts)
    },
    onContinue = { automaticInputs -> onContinueCalls.add(automaticInputs) }
  )

  beforeTest {
    logWriter.clear()
    Logger.configure(
      tag = "Test",
      minimumLogLevel = LogLevel.Verbose,
      logWriters = listOf(logWriter)
    )
    spendingWallet.reset()
    bitcoinWalletService.reset()
    bitcoinWalletService.spendingWallet.value = spendingWallet
    bitcoinWalletService.transactionsData.value = TransactionsDataMock
    bitcoinFeeRateEstimator.reset()
    transactionPriorityPreference.reset()
    currencyConverter.conversionRate = 100_000.0
    fiatCurrencyPreferenceRepository.reset()
  }

  test("shows the coins the send spends and its change at the default arrival time") {
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(halfHourRate)] = Ok(sendPsbt)

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        // 100,000 in, 60,000 sent, 2,000 fee.
        coinsInText.shouldBe("₿100,000")
        coinsInSecondaryText.shouldBeNull()
        changeText.shouldBe("₿38,000")
        changeSecondaryText.shouldBeNull()
      }
      spendingWallet.lastCreatePsbtCoinSelectionStrategy.shouldBe(CoinSelectionStrategy.Default)
    }
  }

  test("a transfer to the wallet's own address doesn't count the recipient output as change") {
    // The PSBT's amount only counts outputs to addresses the wallet doesn't own.
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(halfHourRate)] =
      Ok(sendPsbt.copy(amountSats = 0UL))

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        // 100,000 in, 60,000 sent, 2,000 fee.
        coinsInText.shouldBe("₿100,000")
        changeText.shouldBe("₿38,000")
      }
    }
  }

  test("a send-all to the wallet's own address shows no change") {
    spendingWallet.createPsbtResult = Ok(sendPsbt.copy(amountSats = 0UL))

    stateMachine.test(props.copy(sendAmount = SendAll)) {
      awaitUntilBody<SelectCoinsBodyModel> {
        coinsInText.shouldBe("₿100,000")
        changeText.shouldBe("₿0")
      }
    }
  }

  test("shows fiat amounts first when there are exchange rates") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props.copy(exchangeRates = emptyImmutableList())) {
      awaitUntilBody<SelectCoinsBodyModel> {
        coinsInText.shouldBe("$100.00")
        coinsInSecondaryText.shouldBe("₿100,000")
        changeText.shouldBe("$38.00")
        changeSecondaryText.shouldBe("₿38,000")
      }
    }
  }

  test("the default arrival time follows the customer's preference") {
    transactionPriorityPreference.preference = FASTEST
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(3.0f))] = Ok(sendPsbt)

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        changeText.shouldBe("₿38,000")
        onCoinsIn()
      }
      awaitBodyMock<SendCoinSelectionUiProps>(id = sendCoinSelectionUiStateMachine.id) {
        selectedPriority.shouldBe(FASTEST)
      }
    }
  }

  test("chosen coins are the ones the send spends") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props.copy(selectedOutPoints = setOf(walletCoin))) {
      awaitUntilBody<SelectCoinsBodyModel> {
        coinsInText.shouldBe("₿100,000")
      }
      spendingWallet.lastCreatePsbtCoinSelectionStrategy
        .shouldBe(CoinSelectionStrategy.ManuallySelected(setOf(walletCoin)))
    }
  }

  test("in the pre-built PSBT flow, uses the default arrival time's PSBT") {
    val preBuiltPsbts = PsbtsForSendAmount(
      fastest = null,
      thirtyMinutes = sendPsbt,
      sixtyMinutes = sendPsbt.copy(fee = Fee(BitcoinMoney.sats(1_000)))
    )

    stateMachine.test(props.copy(preBuiltPsbts = preBuiltPsbts)) {
      awaitUntilBody<SelectCoinsBodyModel> {
        changeText.shouldBe("₿38,000")
      }
      spendingWallet.lastCreatePsbtCoinSelectionStrategy.shouldBeNull()
    }
  }

  test("in the pre-built PSBT flow, the picker checks locks against every PSBT's coins") {
    val extraCoin = BdkOutPoint("abc", 1u)
    val preBuiltPsbts = PsbtsForSendAmount(
      // A faster option can spend a coin the others don't.
      fastest = sendPsbt.copy(
        inputs = sendPsbt.inputs +
          BdkTxIn(outpoint = extraCoin, sequence = 0u, witness = emptyList()),
        fee = Fee(BitcoinMoney.sats(3_000))
      ),
      thirtyMinutes = sendPsbt,
      sixtyMinutes = sendPsbt.copy(fee = Fee(BitcoinMoney.sats(1_000)))
    )

    stateMachine.test(props.copy(preBuiltPsbts = preBuiltPsbts)) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onCoinsIn()
      }
      awaitBodyMock<SendCoinSelectionUiProps>(id = sendCoinSelectionUiStateMachine.id) {
        currentInputs.shouldBe(setOf(walletCoin))
        preBuiltInputs.shouldBe(setOf(walletCoin, extraCoin))
      }
    }
  }

  test("in the pre-built PSBT flow, falls back to the speed fee selection starts on") {
    // Fee selection falls back from a missing preferred speed to the fastest one available.
    transactionPriorityPreference.preference = FASTEST
    val preBuiltPsbts = PsbtsForSendAmount(
      fastest = null,
      thirtyMinutes = sendPsbt,
      sixtyMinutes = sendPsbt.copy(fee = Fee(BitcoinMoney.sats(1_000)))
    )

    stateMachine.test(props.copy(preBuiltPsbts = preBuiltPsbts)) {
      awaitUntilBody<SelectCoinsBodyModel> {
        changeText.shouldBe("₿38,000")
        onCoinsIn()
      }
      awaitBodyMock<SendCoinSelectionUiProps>(id = sendCoinSelectionUiStateMachine.id) {
        selectedPriority.shouldBe(THIRTY_MINUTES)
      }
    }
  }

  test("falls back to 60 minutes when the coins can't fund the default arrival time") {
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(halfHourRate)] =
      Err(Error("Insufficient funds"))
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(hourRate)] =
      Ok(sendPsbt.copy(fee = Fee(BitcoinMoney.sats(1_000))))

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        changeText.shouldBe("₿39,000")
        onCoinsIn()
      }
      awaitBodyMock<SendCoinSelectionUiProps>(id = sendCoinSelectionUiStateMachine.id) {
        selectedPriority.shouldBe(SIXTY_MINUTES)
      }
    }
  }

  test("without a transfer to show, the rows have no amounts and Continue still works") {
    spendingWallet.createPsbtResult = Err(Error("Couldn't build"))

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        coinsInText.shouldBeNull()
        changeText.shouldBeNull()
        onContinue()
      }
      onContinueCalls.awaitItem().shouldBe(emptySet())
    }
  }

  test("under automatic selection, Continue passes the coins shown so the send spends them") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onContinue()
      }
      onContinueCalls.awaitItem().shouldBe(sendPsbt.inputs)
    }
  }

  test("with chosen coins, Continue passes no automatic coins") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props.copy(selectedOutPoints = setOf(walletCoin))) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onContinue()
      }
      onContinueCalls.awaitItem().shouldBe(emptySet())
    }
  }

  test("in the pre-built PSBT flow, Continue passes no automatic coins") {
    val preBuiltPsbts =
      PsbtsForSendAmount(fastest = null, thirtyMinutes = sendPsbt, sixtyMinutes = sendPsbt)

    stateMachine.test(props.copy(preBuiltPsbts = preBuiltPsbts)) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onContinue()
      }
      onContinueCalls.awaitItem().shouldBe(emptySet())
    }
  }

  test("for a send-all, Continue passes no automatic coins") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props.copy(sendAmount = SendAll)) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onContinue()
      }
      onContinueCalls.awaitItem().shouldBe(emptySet())
    }
  }

  test("a failed summary build logs only the error type") {
    val txid = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"
    val message = "Insufficient funds: 20000 sat available of 25000 sat needed, input $txid:0"
    spendingWallet.createPsbtResult = Err(Error(message, Error(message)))

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel>()
    }

    val warnings = logWriter.logs.filter { it.message.startsWith("Couldn't build") }
    warnings.map { it.message }.shouldBe(
      List(2) { "Couldn't build a transfer to show its coins (error_type=Error)" }
    )
    warnings.forEach { it.throwable.shouldBeNull() }
    logWriter.logs.map { it.message }.forEach { logged ->
      listOf("20000", "25000", txid).forEach { logged.shouldNotContain(it) }
    }
  }

  test("Coins in opens the picker with the coins the send spends, and Back returns") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onCoinsIn()
      }
      awaitBodyMock<SendCoinSelectionUiProps>(id = sendCoinSelectionUiStateMachine.id) {
        account.shouldBe(props.account)
        recipientAddress.shouldBe(props.recipientAddress)
        sendAmount.shouldBe(props.sendAmount)
        selectedPriority.shouldBe(THIRTY_MINUTES)
        selectedOutPoints.shouldBe(emptySet())
        currentInputs.shouldBe(setOf(walletCoin))
        usePreBuiltPsbts.shouldBe(false)
        onBack()
      }
      awaitUntilBody<SelectCoinsBodyModel>()
    }
  }

  test("a new selection from the picker goes to the caller") {
    val chosen = setOf(walletCoin)
    val rebuiltPsbts = PsbtsForSendAmount(fastest = null, thirtyMinutes = null, sixtyMinutes = sendPsbt)
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onCoinsIn()
      }
      awaitBodyMock<SendCoinSelectionUiProps>(id = sendCoinSelectionUiStateMachine.id) {
        onSelectionChanged(chosen, persistentMapOf(), rebuiltPsbts)
      }
      onSelectionChangedCalls.awaitItem().shouldBe(chosen to rebuiltPsbts)
      awaitUntilBody<SelectCoinsBodyModel>()
    }
  }

  test("a rebuild from the picker works out the coins again, even for the same selection") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        changeText.shouldBe("₿38,000")
        onCoinsIn()
      }
      // A coin automatic selection spent was locked, so the picker rebuilt automatic selection.
      spendingWallet.createPsbtResult = Ok(sendPsbt.copy(fee = Fee(BitcoinMoney.sats(3_000))))
      awaitBodyMock<SendCoinSelectionUiProps>(id = sendCoinSelectionUiStateMachine.id) {
        onSelectionChanged(emptySet(), persistentMapOf(), null)
      }
      onSelectionChangedCalls.awaitItem().shouldBe(emptySet<BdkOutPoint>() to null)
      awaitUntilBody<SelectCoinsBodyModel> {
        changeText.shouldBe("₿37,000")
      }
    }
  }

  test("leaving from the choose-coins screen leaves the coin step") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onCoinsIn()
      }
      awaitBodyMock<SendCoinSelectionUiProps>(id = sendCoinSelectionUiStateMachine.id) {
        onExit()
      }
      onBackCalls.awaitItem()
    }
  }

  test("Back leaves the coin step") {
    spendingWallet.createPsbtResult = Ok(sendPsbt)

    stateMachine.test(props) {
      awaitUntilBody<SelectCoinsBodyModel> {
        onBack()
      }
      onBackCalls.awaitItem()
    }
  }
})

/** The coin in [TransactionsDataMock], worth 100,000 sats. */
private val walletCoin = BdkOutPoint("def", 0u)

private val halfHourRate = FeeRate(2.0f)
private val hourRate = FeeRate(1.0f)

private val sendPsbt = PsbtMock.copy(
  inputs = setOf(BdkTxIn(outpoint = walletCoin, sequence = 0u, witness = emptyList())),
  amountSats = 60_000UL,
  fee = Fee(BitcoinMoney.sats(2_000))
)
