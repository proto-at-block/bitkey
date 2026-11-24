package build.wallet.statemachine.send.fee

import app.cash.turbine.plusAssign
import build.wallet.account.AccountServiceFake
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.address.bitcoinAddressP2WPKH
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError.*
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimatorMock
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.*
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.bitcoin.transactions.TransactionPriorityPreferenceFake
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.compose.collections.immutableListOf
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.money.BitcoinMoney
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryMock
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormMainContentModel.FeeOptionList
import build.wallet.statemachine.core.form.FormMainContentModel.FeeOptionList.FeeOption
import build.wallet.statemachine.core.test
import build.wallet.statemachine.send.fee.FeeSelectionEventTrackerScreenId.*
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiStateMachineImpl
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.clickPrimaryButton
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class FeeSelectionUiStateMachineImplTests : FunSpec({
  val bitcoinTransactionFeeEstimator =
    BitcoinTransactionFeeEstimatorMock()
  val transactionPriorityPreference = TransactionPriorityPreferenceFake()
  val feeOptionListUiStateMachine = FeeOptionListUiStateMachineFake()
  val bitcoinTransactionBaseCalculator = BitcoinTransactionBaseCalculatorMock(BitcoinMoney.zero())
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val accountService = AccountServiceFake()
  val feeEstimationErrorUiStateMachine = FeeEstimationErrorUiStateMachineImpl()
  val frozenOutPointsReader = FrozenOutPointsReaderFake()

  val stateMachine =
    FeeSelectionUiStateMachineImpl(
      bitcoinTransactionFeeEstimator = bitcoinTransactionFeeEstimator,
      transactionPriorityPreference = transactionPriorityPreference,
      feeOptionListUiStateMachine = feeOptionListUiStateMachine,
      transactionBaseCalculator = bitcoinTransactionBaseCalculator,
      bitcoinWalletService = bitcoinWalletService,
      accountService = accountService,
      feeEstimationErrorUiStateMachine = feeEstimationErrorUiStateMachine,
      frozenOutPointsReader = frozenOutPointsReader
    )

  // Uses the real fee option state machines, so tests can check which options are enabled.
  val stateMachineWithRealFeeOptions =
    FeeSelectionUiStateMachineImpl(
      bitcoinTransactionFeeEstimator = bitcoinTransactionFeeEstimator,
      transactionPriorityPreference = transactionPriorityPreference,
      feeOptionListUiStateMachine = FeeOptionListUiStateMachineImpl(
        feeOptionUiStateMachine = FeeOptionUiStateMachineImpl(
          currencyConverter = CurrencyConverterFake(),
          moneyDisplayFormatter = MoneyDisplayFormatterFake
        ),
        fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryMock(turbines::create),
        bitcoinWalletService = bitcoinWalletService,
        frozenOutPointsReader = frozenOutPointsReader,
        // Off, so options are checked as soon as they're shown.
        coinControlFeatureFlag = CoinControlFeatureFlag(FeatureFlagDaoFake())
      ),
      transactionBaseCalculator = bitcoinTransactionBaseCalculator,
      bitcoinWalletService = bitcoinWalletService,
      accountService = accountService,
      feeEstimationErrorUiStateMachine = feeEstimationErrorUiStateMachine,
      frozenOutPointsReader = frozenOutPointsReader
    )

  val onBackCalls = turbines.create<Unit>("on back calls")
  val onContinueCalls = turbines.create<EstimatedTransactionPriority>("on continue calls")

  val props =
    FeeSelectionUiProps(
      recipientAddress = bitcoinAddressP2WPKH,
      sendAmount = ExactAmount(BitcoinMoney.zero()),
      exchangeRates = immutableListOf(),
      onBack = { onBackCalls += Unit },
      onContinue = { priority, _ -> onContinueCalls += priority }
    )

  beforeTest {
    bitcoinWalletService.reset()
    frozenOutPointsReader.reset()
    accountService.reset()
    accountService.setActiveAccount(FullAccountMock)

    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(10.0))
    )
  }

  afterTest {
    bitcoinTransactionFeeEstimator.feesResult =
      Ok(
        mapOf(
          FASTEST to Fee(BitcoinMoney.btc(10.0)),
          THIRTY_MINUTES to Fee(BitcoinMoney.btc(2.0)),
          SIXTY_MINUTES to Fee(BitcoinMoney.btc(1.0))
        )
      )
    transactionPriorityPreference.preference = null
    bitcoinTransactionBaseCalculator.minimumSatsRequired = BitcoinMoney.zero()
    bitcoinTransactionFeeEstimator.latestSelectedOutPoints = null
    bitcoinTransactionFeeEstimator.latestPreselectedInputs = null
  }

  test("option list is created and can select an option") {
    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        header.shouldNotBeNull().headline.shouldBe("Select a transfer speed")
        primaryButton.shouldNotBeNull().text.shouldBe("Continue")

        with(mainContentList.filterIsInstance<FeeOptionList>().first()) {
          options.size.shouldBe(3)
          options[0].verifyFeeOption(
            selected = false
          )
          options[1].verifyFeeOption(
            selected = true
          )
          options[2].verifyFeeOption(
            selected = false
          )
          clickPrimaryButton()
        }
      }

      onContinueCalls.awaitItem().shouldBe(THIRTY_MINUTES)
    }
  }

  test("when no fees are estimated, onContinue is called with default") {
    bitcoinTransactionFeeEstimator.feesResult = Ok(emptyMap())
    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      onContinueCalls.awaitItem().shouldBe(THIRTY_MINUTES)
    }
  }

  test("when there is a priority preference, that value is the default selected") {
    transactionPriorityPreference.preference = FASTEST
    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        with(mainContentList.filterIsInstance<FeeOptionList>().first()) {
          options[0].verifyFeeOption(
            selected = true
          )
          options[1].verifyFeeOption(
            selected = false
          )
          options[2].verifyFeeOption(
            selected = false
          )
        }
      }
    }
  }

  test("when there is a priority preference but there is no fee the default is selected") {
    transactionPriorityPreference.preference = FASTEST
    bitcoinTransactionFeeEstimator.feesResult =
      Ok(
        mapOf(
          THIRTY_MINUTES to Fee(BitcoinMoney.btc(2.0)),
          SIXTY_MINUTES to Fee(BitcoinMoney.btc(1.0))
        )
      )

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        with(mainContentList.filterIsInstance<FeeOptionList>().first()) {
          options[0].verifyFeeOption(
            selected = true
          )
          options[1].verifyFeeOption(
            selected = false
          )
        }
      }
    }
  }

  test("when only the 60 minute fee is available, it is selected") {
    transactionPriorityPreference.preference = FASTEST
    bitcoinTransactionFeeEstimator.feesResult =
      Ok(
        mapOf(
          SIXTY_MINUTES to Fee(BitcoinMoney.btc(1.0))
        )
      )

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        with(mainContentList.filterIsInstance<FeeOptionList>().first()) {
          options[0].verifyFeeOption(
            selected = true
          )
        }

        clickPrimaryButton()
      }

      onContinueCalls.awaitItem().shouldBe(SIXTY_MINUTES)
    }
  }

  test("when pre-built PSBTs only include the 60 minute PSBT, it is selected") {
    transactionPriorityPreference.preference = SIXTY_MINUTES
    val preBuiltPsbts = PsbtsForSendAmount(
      fastest = null,
      thirtyMinutes = null,
      sixtyMinutes = PsbtMock.copy(
        id = "sixty",
        amountSats = 10000UL,
        fee = Fee(BitcoinMoney.btc(0.001))
      )
    )

    stateMachine.test(
      props.copy(
        sendAmount = SendAll,
        preBuiltPsbts = preBuiltPsbts
      )
    ) {
      awaitBody<FormBodyModel> {
        with(mainContentList.filterIsInstance<FeeOptionList>().first()) {
          options.size.shouldBe(1)
          options[0].verifyFeeOption(selected = true)
        }
        clickPrimaryButton()
      }

      onContinueCalls.awaitItem().shouldBe(SIXTY_MINUTES)
    }
  }

  test("when balance is below transaction + fees,  show insufficient funds screen") {
    bitcoinTransactionBaseCalculator.minimumSatsRequired = BitcoinMoney.btc(1.01)
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(1.0))
    )

    stateMachine.test(props.copy(sendAmount = ExactAmount(BitcoinMoney.btc(1.1)))) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      } // loading state
      awaitBody<FormBodyModel> {
        id.shouldBe(FEE_ESTIMATION_INSUFFICIENT_FUNDS_ERROR_SCREEN)
      }
    }
  }

  test("without a selection, fees and options use the whole wallet") {
    stateMachine.test(props.copy(sendAmount = SendAll)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel>()

      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBe(emptySet())
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull()
        .selectedOutPoints.shouldBe(emptySet())
    }
  }

  test("under automatic selection, fees are estimated for the coins the coin step showed") {
    val shown =
      setOf(BdkTxIn(outpoint = BdkOutPoint("abc", 1u), sequence = 0u, witness = emptyList()))

    stateMachine.test(props.copy(automaticInputs = shown)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel>()

      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBe(emptySet())
      bitcoinTransactionFeeEstimator.latestPreselectedInputs.shouldBe(shown)
    }
  }

  test("send-all fees load again when locks change") {
    bitcoinTransactionBaseCalculator.minimumSatsRequired = BitcoinMoney.btc(9.0)

    stateMachine.test(props.copy(sendAmount = SendAll)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel>()
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull()
        .transactionBaseAmount.shouldBe(BitcoinMoney.btc(9.0))

      // Another device locks a coin, so Send Max sends less.
      bitcoinTransactionBaseCalculator.minimumSatsRequired = BitcoinMoney.btc(4.0)
      frozenOutPointsReader.freeze(BdkOutPoint("locked", 0u))

      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel>()
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull()
        .transactionBaseAmount.shouldBe(BitcoinMoney.btc(4.0))
    }
  }

  test("with a selection, fees and options use the selected UTXOs") {
    val selectedUtxo = selectedUtxo(sats = 100_000_000u)
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(10.0)),
      utxos = Utxos(confirmed = setOf(selectedUtxo), unconfirmed = emptySet())
    )
    val selectedOutPoints = setOf(selectedUtxo.outPoint)

    stateMachine.test(props.copy(sendAmount = SendAll, selectedOutPoints = selectedOutPoints)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel>()

      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBe(selectedOutPoints)
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull()
        .selectedOutPoints.shouldBe(selectedOutPoints)
    }
  }

  test("when the unlocked balance is below transaction + fees, show insufficient funds screen") {
    // The wallet balance (10 BTC) covers the transaction, but only 1 BTC of it is unlocked.
    bitcoinTransactionBaseCalculator.minimumSatsRequired = BitcoinMoney.btc(1.01)
    val unlockedUtxo = selectedUtxo(sats = 100_000_000u)
    val lockedUtxo = BdkUtxo(
      outPoint = BdkOutPoint("locked", 0u),
      txOut = BdkTxOut(value = 900_000_000u, scriptPubkey = BdkScriptMock()),
      isSpent = false
    )
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(10.0)),
      utxos = Utxos(confirmed = setOf(unlockedUtxo, lockedUtxo), unconfirmed = emptySet())
    )
    frozenOutPointsReader.freeze(lockedUtxo.outPoint)

    stateMachine.test(props.copy(sendAmount = ExactAmount(BitcoinMoney.btc(1.0)))) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        id.shouldBe(FEE_ESTIMATION_INSUFFICIENT_FUNDS_ERROR_SCREEN)
      }
    }
  }

  test("when the selected UTXOs are below transaction + fees, show insufficient funds screen") {
    // The wallet balance (10 BTC) covers the transaction, but the 1 BTC selection doesn't.
    bitcoinTransactionBaseCalculator.minimumSatsRequired = BitcoinMoney.btc(1.01)
    val selectedUtxo = selectedUtxo(sats = 100_000_000u)
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(10.0)),
      utxos = Utxos(confirmed = setOf(selectedUtxo), unconfirmed = emptySet())
    )

    stateMachine.test(
      props.copy(
        sendAmount = ExactAmount(BitcoinMoney.btc(1.0)),
        selectedOutPoints = setOf(selectedUtxo.outPoint)
      )
    ) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        id.shouldBe(FEE_ESTIMATION_INSUFFICIENT_FUNDS_ERROR_SCREEN)
      }
    }
  }

  // A send-all spending 100,000 sats sends a different amount at each speed.
  val sendAllPsbts = PsbtsForSendAmount(
    fastest = PsbtMock.copy(
      id = "fastest",
      amountSats = 97_000UL,
      fee = Fee(BitcoinMoney.sats(3_000))
    ),
    thirtyMinutes = PsbtMock.copy(
      id = "thirty",
      amountSats = 98_000UL,
      fee = Fee(BitcoinMoney.sats(2_000))
    ),
    sixtyMinutes = PsbtMock.copy(
      id = "sixty",
      amountSats = 99_000UL,
      fee = Fee(BitcoinMoney.sats(1_000))
    )
  )

  test("send-all with pre-built PSBTs keeps every funded speed selectable") {
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.sats(100_000))
    )

    stateMachineWithRealFeeOptions.test(
      props.copy(sendAmount = SendAll, preBuiltPsbts = sendAllPsbts)
    ) {
      awaitBody<FormBodyModel> {
        mainContentList.filterIsInstance<FeeOptionList>().first()
          .options.map { it.enabled }.shouldBe(listOf(true, true, true))
        primaryButton.shouldNotBeNull().isEnabled.shouldBeTrue()
      }
    }
  }

  test("send-all with pre-built PSBTs from a selection keeps every funded speed selectable") {
    val selectedUtxo = selectedUtxo(sats = 100_000u)
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(10.0)),
      utxos = Utxos(confirmed = setOf(selectedUtxo), unconfirmed = emptySet())
    )

    stateMachineWithRealFeeOptions.test(
      props.copy(
        sendAmount = SendAll,
        preBuiltPsbts = sendAllPsbts,
        selectedOutPoints = setOf(selectedUtxo.outPoint)
      )
    ) {
      awaitBody<FormBodyModel> {
        mainContentList.filterIsInstance<FeeOptionList>().first()
          .options.map { it.enabled }.shouldBe(listOf(true, true, true))
        primaryButton.shouldNotBeNull().isEnabled.shouldBeTrue()
      }
    }
  }

  test("onBack is called") {
    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        onBack?.invoke()
      }

      onBackCalls.awaitItem().shouldBe(Unit)
    }
  }

  test("when all fees are the same, FASTEST priority is selected") {
    transactionPriorityPreference.preference = SIXTY_MINUTES
    bitcoinTransactionFeeEstimator.feesResult =
      Ok(
        mapOf(
          FASTEST to Fee(BitcoinMoney.btc(1.0)),
          THIRTY_MINUTES to Fee(BitcoinMoney.btc(1.0)),
          SIXTY_MINUTES to Fee(BitcoinMoney.btc(1.0))
        )
      )

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        with(mainContentList.filterIsInstance<FeeOptionList>().first()) {
          options[0].verifyFeeOption(selected = true)
          options[1].verifyFeeOption(selected = false)
          options[2].verifyFeeOption(selected = false)
        }
        clickPrimaryButton()
      }

      onContinueCalls.awaitItem().shouldBe(FASTEST)
    }
  }

  test("when all fees are the same with pre-built PSBTs, FASTEST is selected") {
    val equalFee = Fee(BitcoinMoney.btc(0.001))
    val preBuiltPsbts = PsbtsForSendAmount(
      fastest = PsbtMock.copy(
        id = "fastest",
        amountSats = 10000UL,
        fee = equalFee
      ),
      thirtyMinutes = PsbtMock.copy(
        id = "thirty",
        amountSats = 10000UL,
        fee = equalFee
      ),
      sixtyMinutes = PsbtMock.copy(
        id = "sixty",
        amountSats = 10000UL,
        fee = equalFee
      )
    )

    stateMachine.test(
      props.copy(
        preBuiltPsbts = preBuiltPsbts
      )
    ) {
      awaitBody<FormBodyModel> {
        with(mainContentList.filterIsInstance<FeeOptionList>().first()) {
          options[0].verifyFeeOption(selected = true)
          options[1].verifyFeeOption(selected = false)
          options[2].verifyFeeOption(selected = false)
        }
        clickPrimaryButton()
      }

      onContinueCalls.awaitItem().shouldBe(FASTEST)
    }
  }

  test("when transaction (with fee) exceeds balance, show correct error screen") {
    bitcoinTransactionFeeEstimator.feesResult = Err(CannotCreatePsbtError(null))

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        header?.headline.shouldBe("We couldn’t send this transaction")
      }
    }
  }

  test("when transaction (with fee) exceeds balance, show error screen") {
    bitcoinTransactionFeeEstimator.feesResult = Err(InsufficientFundsError)

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        id.shouldBe(FEE_ESTIMATION_INSUFFICIENT_FUNDS_ERROR_SCREEN)
      }
    }
  }

  test("when transaction is below dust limit, show error screen") {
    bitcoinTransactionFeeEstimator.feesResult = Err(SpendingBelowDustLimitError)

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        id.shouldBe(FEE_ESTIMATION_BELOW_DUST_LIMIT_ERROR_SCREEN)
      }
    }
  }

  test("if we have trouble constructing a PSBT, show error screen") {
    bitcoinTransactionFeeEstimator.feesResult = Err(CannotCreatePsbtError("generic message"))

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        id.shouldBe(FEE_ESTIMATION_PSBT_CONSTRUCTION_ERROR_SCREEN)
      }
    }
  }

  test("show error screen when we do not have sufficient funds to send all") {
    bitcoinTransactionBaseCalculator.minimumSatsRequired = BitcoinMoney.btc(-1.00)

    stateMachine.test(
      props.copy(
        sendAmount = SendAll
      )
    ) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        id.shouldBe(FEE_ESTIMATION_INSUFFICIENT_FUNDS_ERROR_SCREEN)
      }
    }
  }

  test("skips loading state when pre-built PSBTs are provided") {
    val preBuiltPsbts = PsbtsForSendAmount(
      fastest = PsbtMock.copy(
        id = "fastest",
        amountSats = 10000UL,
        fee = Fee(BitcoinMoney.btc(0.001))
      ),
      thirtyMinutes = PsbtMock.copy(
        id = "thirty",
        amountSats = 10000UL,
        fee = Fee(BitcoinMoney.btc(0.0005))
      ),
      sixtyMinutes = PsbtMock.copy(
        id = "sixty",
        amountSats = 10000UL,
        fee = Fee(BitcoinMoney.btc(0.0003))
      )
    )

    stateMachine.test(
      props.copy(
        preBuiltPsbts = preBuiltPsbts
      )
    ) {
      // Should skip loading and go directly to fee selection
      awaitBody<FormBodyModel> {
        header.shouldNotBeNull().headline.shouldBe("Select a transfer speed")
        primaryButton.shouldNotBeNull().text.shouldBe("Continue")

        with(mainContentList.filterIsInstance<FeeOptionList>().first()) {
          options.size.shouldBe(3)
          clickPrimaryButton()
        }
      }

      onContinueCalls.awaitItem().shouldBe(THIRTY_MINUTES)
    }
  }
})

private fun FeeOption.verifyFeeOption(selected: Boolean) {
  this.selected.shouldBe(selected)
}

private fun selectedUtxo(sats: ULong) =
  BdkUtxo(
    outPoint = BdkOutPoint("selected", 0u),
    txOut = BdkTxOut(value = sats, scriptPubkey = BdkScriptMock()),
    isSpent = false
  )
