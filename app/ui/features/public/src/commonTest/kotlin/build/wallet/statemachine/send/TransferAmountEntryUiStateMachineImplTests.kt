package build.wallet.statemachine.send

import app.cash.turbine.plusAssign
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.compose.collections.immutableListOf
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.limit.DailySpendingLimitStatus
import build.wallet.limit.MobilePayServiceMock
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.money.currency.BTC
import build.wallet.money.currency.USD
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryMock
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.exchange.ExchangeRate
import build.wallet.money.exchange.ExchangeRateServiceFake
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.statemachine.StateMachineMock
import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.core.testWithVirtualTime
import build.wallet.statemachine.keypad.KeypadModel
import build.wallet.statemachine.money.amount.MoneyAmountEntryModel
import build.wallet.statemachine.money.calculator.MoneyCalculatorModel
import build.wallet.statemachine.money.calculator.MoneyCalculatorUiProps
import build.wallet.statemachine.money.calculator.MoneyCalculatorUiStateMachine
import build.wallet.statemachine.send.amountentry.SmartBarModel
import build.wallet.statemachine.send.amountentry.SmartBarUiProps
import build.wallet.statemachine.send.amountentry.SmartBarUiStateMachine
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilSheet
import build.wallet.statemachine.ui.matchers.shouldBeDisabled
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.toolbar.ToolbarTitleModel
import com.github.michaelbull.result.Err
import com.ionspin.kotlin.bignum.decimal.toBigDecimal
import kotlinx.datetime.Clock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class TransferAmountEntryUiStateMachineImplTests : FunSpec({
  val conversionRate = 3.3333
  val bitcoinBalance = BitcoinMoney.btc(5.0)

  // Assuming primary currency is USD and secondary is BTC
  val balancePrimaryAmount = FiatMoney.usd(16.67)
  val balanceSecondaryAmount = bitcoinBalance

  val defaultSecondaryAmount = BitcoinMoney.sats(1000)
  val exchangeRates = immutableListOf(
    ExchangeRate(
      fromCurrency = BTC.textCode,
      toCurrency = USD.textCode,
      rate = conversionRate,
      timeRetrieved = Clock.System.now()
    )
  )
  val defaultMoneyCalculatorModel =
    MoneyCalculatorModel(
      primaryAmount = FiatMoney.usd(1.0),
      secondaryAmount = defaultSecondaryAmount,
      amountModel =
        MoneyAmountEntryModel(
          primaryAmount = "$1",
          primaryAmountGhostedSubstringRange = null,
          secondaryAmount = "1000 sats"
        ),
      keypadModel = KeypadModel(showDecimal = true, onButtonPress = {})
    )
  val moneyCalculatorUiStateMachine =
    object : MoneyCalculatorUiStateMachine,
      StateMachineMock<MoneyCalculatorUiProps, MoneyCalculatorModel>(
        defaultMoneyCalculatorModel
      ) {}

  val smartBarUiStateMachine =
    object : SmartBarUiStateMachine,
      StateMachineMock<SmartBarUiProps, SmartBarModel?>(
        null
      ) {}
  val mobilePayService = MobilePayServiceMock(turbines::create)

  val fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryMock(turbines::create)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val exchangeRateService = ExchangeRateServiceFake()
  val coinControlFeatureFlag = CoinControlFeatureFlag(FeatureFlagDaoFake())
  val frozenOutPointsReader = FrozenOutPointsReaderFake()
  val stateMachine = TransferAmountEntryUiStateMachineImpl(
    currencyConverter = CurrencyConverterFake(conversionRate = 3.3333),
    moneyCalculatorUiStateMachine = moneyCalculatorUiStateMachine,
    moneyDisplayFormatter = MoneyDisplayFormatterFake,
    fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
    bitcoinWalletService = bitcoinWalletService,
    smartBarUiStateMachine = smartBarUiStateMachine,
    exchangeRateService = exchangeRateService,
    coinControlFeatureFlag = coinControlFeatureFlag,
    frozenOutPointsReader = frozenOutPointsReader
  )

  val onContinueClickCalls = turbines.create<ContinueTransferParams>("onContinueClick calls")

  val props =
    TransferAmountEntryUiProps(
      onBack = {},
      initialAmount = FiatMoney.usd(1.0),
      onContinueClick = { onContinueClickCalls += it },
      exchangeRates = exchangeRates,
      flow = TransferAmountEntryUiProps.Flow.Send(allowSendAll = true)
    )
  val sellProps =
    props.copy(
      flow = TransferAmountEntryUiProps.Flow.Sell(
        minAmount = BitcoinMoney.btc(0.3),
        maxAmount = BitcoinMoney.btc(0.9)
      )
    )

  beforeTest {
    mobilePayService.reset()
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable
    bitcoinWalletService.reset()
    exchangeRateService.reset()
    coinControlFeatureFlag.reset()
    frozenOutPointsReader.reset()
    smartBarUiStateMachine.reset()

    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = bitcoinBalance)
    )
  }

  beforeTest {
    moneyCalculatorUiStateMachine.emitModel(defaultMoneyCalculatorModel)
  }

  test("initial balance amount and balance update") {
    stateMachine.test(props) {
      awaitBody<TransferAmountBodyModel> {
        toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle.shouldBe("\$16.67 available")
        moneyCalculatorUiStateMachine.props.inputAmountCurrency.shouldBe(USD)
        moneyCalculatorUiStateMachine.props.secondaryDisplayAmountCurrency
          .shouldBe(BTC)
      }

      bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
        balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(10.0))
      )

      // After balance update – now with amount from balance provider
      awaitBody<TransferAmountBodyModel> {
        toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle.shouldBe("\$33.33 available")
      }
    }
  }

  test("initial amount in btc") {
    stateMachine.test(props.copy(initialAmount = BitcoinMoney.btc(1.0))) {
      awaitBody<TransferAmountBodyModel> {
        toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle
          .shouldBe("₿500,000,000 available")
        moneyCalculatorUiStateMachine.props.inputAmountCurrency.shouldBe(BTC)
        moneyCalculatorUiStateMachine.props.secondaryDisplayAmountCurrency
          .shouldBe(USD)
      }
    }
  }

  test("entered amount at exactly balance") {
    stateMachine.test(props) {
      awaitBody<TransferAmountBodyModel> {
        toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle.shouldBe("\$16.67 available")
      }

      moneyCalculatorUiStateMachine.emitModel(
        defaultMoneyCalculatorModel.copy(
          primaryAmount = balancePrimaryAmount,
          secondaryAmount = balanceSecondaryAmount
        )
      )

      awaitBody<TransferAmountBodyModel>()
    }
  }

  test("entered amount above balance in fiat") {
    stateMachine.test(props) {
      awaitBody<TransferAmountBodyModel> {
        toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle.shouldBe("\$16.67 available")
      }

      val primaryAmountAboveBalance = balancePrimaryAmount + FiatMoney.usd(0.1)
      moneyCalculatorUiStateMachine.emitModel(
        defaultMoneyCalculatorModel.copy(
          primaryAmount = primaryAmountAboveBalance,
          secondaryAmount =
            BitcoinMoney(
              currency = BTC,
              primaryAmountAboveBalance.value.divide(
                conversionRate.toBigDecimal(),
                BTC.decimalMode()
              )
            )
        )
      )

      awaitBody<TransferAmountBodyModel>()
    }
  }

  test("sell flow shows allowed range and keeps amount enabled when amount is valid") {
    val validSellAmountModel =
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.usd(2.0),
        secondaryAmount = BitcoinMoney.btc(0.6),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$2.00",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "60,000,000 sats"
          )
      )
    moneyCalculatorUiStateMachine.emitModel(validSellAmountModel)

    stateMachine.test(sellProps) {
      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        onSwapCurrencyClick.shouldNotBeNull()
        primaryButton.isEnabled.shouldBeTrue()
      }
    }
  }

  test("sell flow shows allowed range and keeps amount enabled when amount is below minimum") {
    moneyCalculatorUiStateMachine.emitModel(
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.usd(0.5),
        secondaryAmount = BitcoinMoney.btc(0.15),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$0.50",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "15,000,000 sats"
          )
      )
    )

    stateMachine.test(sellProps) {
      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        amountModel.secondaryAmount.shouldBe("Minimum sell amount is $1.00")
        amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
        onSwapCurrencyClick.shouldBeNull()
        primaryButton.shouldBeDisabled()
      }
    }
  }

  test("sell flow shows allowed range and keeps amount enabled when amount is above maximum") {
    moneyCalculatorUiStateMachine.emitModel(
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.usd(4.0),
        secondaryAmount = BitcoinMoney.btc(1.2),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$4.00",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "120,000,000 sats"
          )
      )
    )

    stateMachine.test(sellProps) {
      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        amountModel.secondaryAmount.shouldBe("Maximum sell amount is $3.00")
        amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
        onSwapCurrencyClick.shouldBeNull()
        primaryButton.shouldBeDisabled()
      }
    }
  }

  test("sell flow shows balance message and keeps amount enabled when amount exceeds available balance") {
    moneyCalculatorUiStateMachine.emitModel(
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.usd(20.0),
        secondaryAmount = BitcoinMoney.btc(6.0),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$20.00",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "600,000,000 sats"
          )
      )
    )

    stateMachine.test(sellProps) {
      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        amountModel.secondaryAmount.shouldBe("Amount exceeds available balance")
        amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
        onSwapCurrencyClick.shouldBeNull()
        shouldTriggerContextualErrorFeedback.shouldBeTrue()
        primaryButton.shouldBeDisabled()
      }
    }
  }

  test("sell flow shows insufficient balance message when balance is below minimum sell amount") {
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(0.1))
    )

    moneyCalculatorUiStateMachine.emitModel(
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.usd(0.1),
        secondaryAmount = BitcoinMoney.btc(0.03),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$0.10",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "3,000,000 sats"
          )
      )
    )

    stateMachine.test(sellProps) {
      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        amountModel.secondaryAmount.shouldBe("Minimum sell amount is $1.00")
        amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
        primaryButton.shouldBeDisabled()
      }
    }
  }

  test("sell flow shows no error at zero entry when balance is below minimum sell amount") {
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(0.1))
    )

    moneyCalculatorUiStateMachine.emitModel(
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.zeroUsd(),
        secondaryAmount = BitcoinMoney.zero(),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$0",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "0 sats"
          )
      )
    )

    stateMachine.test(sellProps) {
      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        amountModel.secondaryAmount.shouldBe("0 sats")
        amountContextLineTreatment.shouldBe(LabelTreatment.Secondary)
        primaryButton.shouldBeDisabled()
      }
    }
  }

  test("sell flow keeps a standard continue button and no smart bar when hardware would be required") {
    mobilePayService.status = DailySpendingLimitStatus.RequiresHardware
    moneyCalculatorUiStateMachine.emitModel(
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.usd(2.0),
        secondaryAmount = BitcoinMoney.btc(0.6),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$2.00",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "60,000,000 sats"
          )
      )
    )

    stateMachine.test(sellProps) {
      awaitBody<TransferAmountBodyModel> {
        smartBarModel.shouldBeNull()
        useSmartBar.shouldBeFalse()
        primaryButton.treatment.shouldBe(ButtonModel.Treatment.Primary)
        primaryButton.leadingIcon.shouldBeNull()
        onSwapCurrencyClick.shouldNotBeNull()
        primaryButton.isEnabled.shouldBeTrue()
      }
    }
  }

  test("send flow shows swap control before a valid amount is entered") {
    moneyCalculatorUiStateMachine.emitModel(
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.zeroUsd(),
        secondaryAmount = BitcoinMoney.zero(),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$0",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "0 sats"
          )
      )
    )

    stateMachine.test(props.copy(initialAmount = FiatMoney.zeroUsd())) {
      awaitBody<TransferAmountBodyModel> {
        onSwapCurrencyClick.shouldNotBeNull()
        useSmartBar.shouldBeTrue()
        primaryButton.shouldBeDisabled()
      }
    }
  }

  context("Send Max is Available") {
    test("Should show smart bar and keep amount hero enabled if spending above balance") {
      val primaryAmountAboveBalance = balancePrimaryAmount + FiatMoney.usd(0.1)
      val secondaryAmountAboveBalance = BitcoinMoney(
        currency = BTC,
        primaryAmountAboveBalance.value.divide(
          conversionRate.toBigDecimal(),
          BTC.decimalMode()
        )
      )
      moneyCalculatorUiStateMachine.emitModel(
        defaultMoneyCalculatorModel.copy(
          primaryAmount = primaryAmountAboveBalance,
          secondaryAmount = secondaryAmountAboveBalance
        )
      )

      stateMachine.test(props) {
        awaitBody<TransferAmountBodyModel> {
          amountDisabled.shouldBeFalse()
          useSmartBar.shouldBeTrue()
  
          amountModel.secondaryAmount.shouldBe("Amount exceeds available balance")
          amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
          onSwapCurrencyClick.shouldBeNull()
          shouldTriggerContextualErrorFeedback.shouldBeTrue()
          primaryButton.shouldBeDisabled()
        }

        smartBarUiStateMachine.props.transferAmountState
          .shouldBe(TransferAmountUiState.ValidAmountEnteredUiState.AmountEqualOrAboveBalanceUiState)
      }
    }

    test("Should reserve smart bar space before send max is shown") {
      val primaryAmountBelowBalance = balancePrimaryAmount - FiatMoney.usd(0.1)
      val secondaryAmountBelowBalance = BitcoinMoney(
        currency = BTC,
        primaryAmountBelowBalance.value.divide(
          conversionRate.toBigDecimal(),
          BTC.decimalMode()
        )
      )
      moneyCalculatorUiStateMachine.emitModel(
        defaultMoneyCalculatorModel.copy(
          primaryAmount = primaryAmountBelowBalance,
          secondaryAmount = secondaryAmountBelowBalance
        )
      )

      stateMachine.test(props) {
        awaitBody<TransferAmountBodyModel> {
          toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle.shouldBe("\$16.67 available")
          useSmartBar.shouldBeTrue()
        }
      }

      stateMachine.test(props) {
        awaitBody<TransferAmountBodyModel> {
          amountDisabled.shouldBeFalse()
          useSmartBar.shouldBeTrue()
        }
      }
    }

    test("Should not show smart bar when user has no balance") {
      bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
        balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(0.0))
      )

      val zeroBalanceProps = props.copy(initialAmount = FiatMoney.usd(0.0))
      moneyCalculatorUiStateMachine.emitModel(
        defaultMoneyCalculatorModel.copy(
          primaryAmount = FiatMoney.zero(USD),
          secondaryAmount = BitcoinMoney.zero(),
          amountModel =
            MoneyAmountEntryModel(
              primaryAmount = "$0",
              primaryAmountGhostedSubstringRange = null,
              secondaryAmount = "0 sats"
            )
        )
      )

      stateMachine.testWithVirtualTime(zeroBalanceProps) {
        awaitBody<TransferAmountBodyModel> {
          amountDisabled.shouldBeFalse()
          useSmartBar.shouldBeFalse()
  
          amountModel.secondaryAmount.shouldBe("0 sats")
          amountContextLineTreatment.shouldBe(LabelTreatment.Secondary)
          onSwapCurrencyClick.shouldNotBeNull()
          shouldTriggerContextualErrorFeedback.shouldBeFalse()
          primaryButton.isEnabled.shouldBeFalse()
        }

        val primaryAmountBelowBalance = balancePrimaryAmount - FiatMoney.usd(0.1)
        val secondaryAmountBelowBalance = BitcoinMoney(
          currency = BTC,
          primaryAmountBelowBalance.value.divide(
            conversionRate.toBigDecimal(),
            BTC.decimalMode()
          )
        )
        moneyCalculatorUiStateMachine.emitModel(
          defaultMoneyCalculatorModel.copy(
            primaryAmount = primaryAmountBelowBalance,
            secondaryAmount = secondaryAmountBelowBalance
          )
        )

        // With input; we should keep the amount enabled and the continue button disabled.
        awaitBody<TransferAmountBodyModel> {
          amountDisabled.shouldBeFalse()
          useSmartBar.shouldBeFalse()
          amountModel.secondaryAmount.shouldBe("Amount exceeds available balance")
          amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
          onSwapCurrencyClick.shouldBeNull()
          shouldTriggerContextualErrorFeedback.shouldBeTrue()
          primaryButton.isEnabled.shouldBeFalse()
        }
      }
    }
  }

  test("sell flow shows minimum sell message at zero balance then exceeds-balance on entry") {
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.zero())
    )

    val zeroAmountModel =
      defaultMoneyCalculatorModel.copy(
        primaryAmount = FiatMoney.zeroUsd(),
        secondaryAmount = BitcoinMoney.zero(),
        amountModel =
          MoneyAmountEntryModel(
            primaryAmount = "$0",
            primaryAmountGhostedSubstringRange = null,
            secondaryAmount = "0 sats"
          )
      )
    moneyCalculatorUiStateMachine.emitModel(zeroAmountModel)

    stateMachine.test(sellProps.copy(initialAmount = FiatMoney.zeroUsd())) {
      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        amountModel.secondaryAmount.shouldBe("0 sats")
        amountContextLineTreatment.shouldBe(LabelTreatment.Secondary)
        onSwapCurrencyClick.shouldNotBeNull()
        shouldTriggerContextualErrorFeedback.shouldBeFalse()
        primaryButton.shouldBeDisabled()
      }

      moneyCalculatorUiStateMachine.emitModel(
        defaultMoneyCalculatorModel.copy(
          primaryAmount = FiatMoney.usd(1.0),
          secondaryAmount = BitcoinMoney.btc(0.3),
          amountModel =
            MoneyAmountEntryModel(
              primaryAmount = "$1.00",
              primaryAmountGhostedSubstringRange = null,
              secondaryAmount = "30,000,000 sats"
            )
        )
      )

      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        amountModel.secondaryAmount.shouldBe("Amount exceeds available balance")
        amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
        onSwapCurrencyClick.shouldBeNull()
        shouldTriggerContextualErrorFeedback.shouldBeTrue()
        primaryButton.shouldBeDisabled()
      }
    }
  }

  test("Should keep above-balance state when send all is unavailable and amount also exceeds max") {
    val primaryAmountAboveBalance = balancePrimaryAmount + FiatMoney.usd(0.1)
    val secondaryAmountAboveBalance = BitcoinMoney(
      currency = BTC,
      primaryAmountAboveBalance.value.divide(
        conversionRate.toBigDecimal(),
        BTC.decimalMode()
      )
    )
    moneyCalculatorUiStateMachine.emitModel(
      defaultMoneyCalculatorModel.copy(
        primaryAmount = primaryAmountAboveBalance,
        secondaryAmount = secondaryAmountAboveBalance
      )
    )

    stateMachine.test(
      props.copy(
        flow =
          TransferAmountEntryUiProps.Flow.Send(
            allowSendAll = false,
            maxAmount = BitcoinMoney.btc(1.0)
          )
      )
    ) {
      awaitBody<TransferAmountBodyModel> {
        amountDisabled.shouldBeFalse()

        amountModel.secondaryAmount.shouldBe("Amount exceeds available balance")
        amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
        onSwapCurrencyClick.shouldBeNull()
        shouldTriggerContextualErrorFeedback.shouldBeTrue()
        primaryButton.shouldBeDisabled()
        smartBarModel.shouldBeNull()
      }

      smartBarUiStateMachine.props.transferAmountState
        .shouldBe(TransferAmountUiState.InvalidAmountEnteredUiState.InvalidAmountEqualOrAboveBalanceUiState)
    }
  }

  test("given exchange rates are null, should not show fiat amount") {
    stateMachine.test(props.copy(exchangeRates = null, initialAmount = BitcoinMoney.btc(1.0))) {
      awaitBody<TransferAmountBodyModel> {
        toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle.shouldBe("₿500,000,000 available")
      }
    }
  }

  test("fiat entry without bitcoin conversion shows retryable exchange rate error when refresh fails") {
    exchangeRateService.syncRatesResult = com.github.michaelbull.result.Err(Error("sync failed"))
    moneyCalculatorUiStateMachine.emitModel(
      MoneyCalculatorModel(
        primaryAmount = FiatMoney.usd(1.0),
        secondaryAmount = null,
        amountModel = MoneyAmountEntryModel(
          primaryAmount = "$1",
          primaryAmountGhostedSubstringRange = null,
          secondaryAmount = null
        ),
        keypadModel = KeypadModel(showDecimal = true, onButtonPress = {})
      )
    )
    val onBackCalls = turbines.create<Unit>("onBack calls")

    stateMachine.test(
      props.copy(
        exchangeRates = null,
        initialAmount = FiatMoney.zeroUsd(),
        onBack = { onBackCalls += Unit }
      )
    ) {
      awaitBody<LoadingSuccessBodyModel>()
      awaitBody<FormBodyModel> {
        header.shouldNotBeNull().headline.shouldBe("Exchange rates unavailable")
        primaryButton.shouldNotBeNull().text.shouldBe("Try again")
        secondaryButton.shouldNotBeNull().text.shouldBe("Go back")
        secondaryButton.shouldNotBeNull().onClick()
      }
      onBackCalls.awaitItem().shouldBe(Unit)
    }
  }

  test("Entering amount should change requiresHardware status") {
    // Emit a zero entry
    moneyCalculatorUiStateMachine.emitModel(
      MoneyCalculatorModel(
        primaryAmount = FiatMoney.zeroUsd(),
        secondaryAmount = BitcoinMoney.zero(),
        amountModel = MoneyAmountEntryModel(
          primaryAmount = "$0",
          primaryAmountGhostedSubstringRange = null,
          secondaryAmount = "0 sats"
        ),
        keypadModel = KeypadModel(showDecimal = true, onButtonPress = {})
      )
    )

    stateMachine.test(props) {
      // Amount entered should be zero right now, so requiresHardware should be false
      awaitBody<TransferAmountBodyModel>()

      moneyCalculatorUiStateMachine.emitModel(defaultMoneyCalculatorModel)

      awaitBody<TransferAmountBodyModel>()
    }
  }

  test("Entering amount above balance should use balance to check if hardware needed") {
    val amountAboveBalance = defaultMoneyCalculatorModel.copy(
      primaryAmount = FiatMoney.usd(21.0),
      secondaryAmount = BitcoinMoney.btc(10.0),
      amountModel =
        MoneyAmountEntryModel(
          primaryAmount = "$21.00",
          primaryAmountGhostedSubstringRange = null,
          secondaryAmount = "1,000,000,000 sats"
        )
    )

    moneyCalculatorUiStateMachine.emitModel(amountAboveBalance)

    stateMachine.test(props) {
      awaitBody<TransferAmountBodyModel>()
    }
  }

  // TODO(W-1789): fix and enable test - it currently fails when targeting iOS.
  xtest("currency values swap in moneyCalculatorStateMachine onSwapCurrencyClick") {
    stateMachine.test(props) {
      awaitBody<TransferAmountBodyModel> {
        moneyCalculatorUiStateMachine.props.inputAmountCurrency.shouldBe(USD)
        moneyCalculatorUiStateMachine.props.secondaryDisplayAmountCurrency
          .shouldBe(BTC)
      }
      awaitBody<TransferAmountBodyModel> {
        moneyCalculatorUiStateMachine.props.inputAmountCurrency.shouldBe(USD)
        moneyCalculatorUiStateMachine.props.secondaryDisplayAmountCurrency
          .shouldBe(BTC)
        onSwapCurrencyClick?.invoke()
      }

      // TODO(W-1789): fix test - this model currently does not emit.
      awaitBody<TransferAmountBodyModel> {
        moneyCalculatorUiStateMachine.props.inputAmountCurrency.shouldBe(BTC)
        moneyCalculatorUiStateMachine.props.secondaryDisplayAmountCurrency
          .shouldBe(USD)
      }

      awaitBody<TransferAmountBodyModel> {
        moneyCalculatorUiStateMachine.props.inputAmountCurrency.shouldBe(BTC)
        moneyCalculatorUiStateMachine.props.secondaryDisplayAmountCurrency
          .shouldBe(USD)
      }
    }
  }

  context("with locked coins") {
    // A 5 BTC balance ($16.67) made of a 3 BTC coin ($10.00) and a locked 2 BTC coin ($6.67).
    fun coin(
      txid: String,
      btc: Long,
    ) = BdkUtxo(
      outPoint = BdkOutPoint(txid, 0u),
      txOut = BdkTxOut(value = (btc * 100_000_000).toULong(), scriptPubkey = BdkScriptMock()),
      isSpent = false
    )
    val unlockedCoin = coin("unlocked", 3)
    val lockedCoin = coin("locked", 2)
    val transactionsDataWithLockableCoin = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = bitcoinBalance),
      utxos = Utxos(confirmed = setOf(unlockedCoin, lockedCoin), unconfirmed = emptySet())
    )

    fun calculatorModel(
      usd: Double,
      btc: Double,
    ) = defaultMoneyCalculatorModel.copy(
      primaryAmount = FiatMoney.usd(usd),
      secondaryAmount = BitcoinMoney.btc(btc),
      amountModel = MoneyAmountEntryModel(
        primaryAmount = "$$usd",
        primaryAmountGhostedSubstringRange = null,
        secondaryAmount = "$btc BTC"
      )
    )
    // Above the $10.00 unlocked balance, below the $16.67 full balance.
    val amountAboveUnlockedBalance = calculatorModel(usd = 12.0, btc = 3.6)
    val amountAboveFullBalance = calculatorModel(usd = 20.0, btc = 6.0)
    val amountBelowUnlockedBalance = calculatorModel(usd = 5.0, btc = 1.5)

    val exceedsUnlocked = "Amount exceeds unlocked balance"

    beforeTest {
      bitcoinWalletService.transactionsData.value = transactionsDataWithLockableCoin
      coinControlFeatureFlag.setFlagValue(true)
      frozenOutPointsReader.freeze(lockedCoin.outPoint)
    }

    test("an amount between the unlocked and full balance exceeds the unlocked balance") {
      moneyCalculatorUiStateMachine.emitModel(amountAboveUnlockedBalance)

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.amountModel.secondaryAmount == exceedsUnlocked }
        ) {
          // The title keeps the full balance.
          toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle
            .shouldBe("\$16.67 available")
          amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
          onAmountContextLineInfoClick.shouldNotBeNull()
          shouldTriggerContextualErrorFeedback.shouldBeTrue()
          onSwapCurrencyClick.shouldBeNull()
          primaryButton.shouldBeDisabled()
          useSmartBar.shouldBeTrue()
        }

        smartBarUiStateMachine.props.transferAmountState
          .shouldBe(TransferAmountUiState.ValidAmountEnteredUiState.AmountEqualOrAboveBalanceUiState)
        smartBarUiStateMachine.props.hasLockedCoins.shouldBeTrue()
      }
    }

    test("Send Max sends everything that isn't locked") {
      moneyCalculatorUiStateMachine.emitModel(amountAboveUnlockedBalance)

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.amountModel.secondaryAmount == exceedsUnlocked }
        )

        // The spending wallet leaves locked coins out of a send-all.
        smartBarUiStateMachine.props.onSendMaxClick()
        onContinueClickCalls.awaitItem().sendAmount.shouldBe(SendAll)
      }
    }

    test("an amount above the full balance keeps the insufficient funds message") {
      moneyCalculatorUiStateMachine.emitModel(amountAboveFullBalance)
      // The rest of the body looks the same before and after locked coins are read, and the
      // Smart Bar only shows once they are, so give it a model to wait for.
      smartBarUiStateMachine.emitModel(
        SmartBarModel(
          title = LabelModel.StringWithStyledSubstringModel.from(
            string = "Send Max",
            substringToColor = emptyMap()
          ),
          onClick = {}
        )
      )

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.smartBarModel != null }
        ) {
          amountModel.secondaryAmount.shouldBe("Amount exceeds available balance")
          amountContextLineTreatment.shouldBe(LabelTreatment.Destructive)
          onAmountContextLineInfoClick.shouldBeNull()
          primaryButton.shouldBeDisabled()
        }

        smartBarUiStateMachine.props.transferAmountState
          .shouldBe(TransferAmountUiState.ValidAmountEnteredUiState.AmountEqualOrAboveBalanceUiState)
        smartBarUiStateMachine.props.hasLockedCoins.shouldBeTrue()
        cancelAndIgnoreRemainingEvents()
      }
    }

    test("an amount below the unlocked balance can continue") {
      moneyCalculatorUiStateMachine.emitModel(amountBelowUnlockedBalance)

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          // Continue stays disabled until locked coins are read.
          matching = { it.primaryButton.isEnabled }
        ) {
          amountModel.secondaryAmount.shouldBe("1.5 BTC")
          amountContextLineTreatment.shouldBe(LabelTreatment.Secondary)
          onAmountContextLineInfoClick.shouldBeNull()
          primaryButton.onClick()
        }
        smartBarUiStateMachine.props.hasLockedCoins.shouldBeTrue()

        onContinueClickCalls.awaitItem().sendAmount
          .shouldBe(ExactAmount(BitcoinMoney.btc(1.5)))
        cancelAndIgnoreRemainingEvents()
      }
    }

    test("the info icon opens the locked balance sheet, and Got it closes it") {
      moneyCalculatorUiStateMachine.emitModel(amountAboveUnlockedBalance)

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.amountModel.secondaryAmount == exceedsUnlocked }
        ) {
          onAmountContextLineInfoClick.shouldNotBeNull().invoke()
        }

        awaitUntilSheet<LockedBalanceSheetModel> {
          header.shouldNotBeNull().headline.shouldBe("Amount available")
          lockedAmountText.shouldBe("\$6.67 of \$16.67")
          lockedFraction.shouldBe(0.4f)
          primaryButton.shouldNotBeNull().text.shouldBe("Got it")
          // Nothing opens the coin list yet, so its button is hidden.
          secondaryButton.shouldBeNull()
          primaryButton.shouldNotBeNull().onClick()
        }

        awaitItem().bottomSheetModel.shouldBeNull()
      }
    }

    test("the sheet's Manage UTXO button closes it and opens the coin list") {
      val onManageLockedCoinsCalls = turbines.create<Unit>("onManageLockedCoins calls")
      moneyCalculatorUiStateMachine.emitModel(amountAboveUnlockedBalance)

      stateMachine.test(
        props.copy(
          flow = TransferAmountEntryUiProps.Flow.Send(
            onManageLockedCoins = { onManageLockedCoinsCalls += Unit }
          )
        )
      ) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.amountModel.secondaryAmount == exceedsUnlocked }
        ) {
          onAmountContextLineInfoClick.shouldNotBeNull().invoke()
        }

        awaitUntilSheet<LockedBalanceSheetModel> {
          secondaryButton.shouldNotBeNull().text.shouldBe("Manage UTXO")
          secondaryButton.shouldNotBeNull().onClick()
        }

        onManageLockedCoinsCalls.awaitItem()
        awaitItem().bottomSheetModel.shouldBeNull()
      }
    }

    test("the sheet shows bitcoin amounts when the amount is entered in bitcoin") {
      moneyCalculatorUiStateMachine.emitModel(
        defaultMoneyCalculatorModel.copy(
          primaryAmount = BitcoinMoney.btc(3.6),
          secondaryAmount = FiatMoney.usd(12.0)
        )
      )

      stateMachine.test(props.copy(initialAmount = BitcoinMoney.btc(3.6))) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.amountModel.secondaryAmount == exceedsUnlocked }
        ) {
          onAmountContextLineInfoClick.shouldNotBeNull().invoke()
        }

        awaitUntilSheet<LockedBalanceSheetModel> {
          lockedAmountText.shouldBe("₿200,000,000 of ₿500,000,000")
        }
      }
    }

    test("unlocking the coins goes back to the full balance") {
      moneyCalculatorUiStateMachine.emitModel(amountAboveUnlockedBalance)

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.amountModel.secondaryAmount == exceedsUnlocked }
        )

        frozenOutPointsReader.freeze()

        awaitBody<TransferAmountBodyModel> {
          amountModel.secondaryAmount.shouldBe("3.6 BTC")
          onAmountContextLineInfoClick.shouldBeNull()
          primaryButton.isEnabled.shouldBeTrue()
        }
        smartBarUiStateMachine.props.hasLockedCoins.shouldBeFalse()
      }
    }

    test("a sheet hidden by unlocking the coins doesn't come back when coins are locked again") {
      moneyCalculatorUiStateMachine.emitModel(amountAboveUnlockedBalance)

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.amountModel.secondaryAmount == exceedsUnlocked }
        ) {
          onAmountContextLineInfoClick.shouldNotBeNull().invoke()
        }
        awaitUntilSheet<LockedBalanceSheetModel>()

        // Unlocking hides the sheet without anyone closing it.
        frozenOutPointsReader.freeze()
        awaitUntil {
          (it.body as? TransferAmountBodyModel)?.amountModel?.secondaryAmount == "3.6 BTC"
        }.bottomSheetModel.shouldBeNull()

        frozenOutPointsReader.freeze(lockedCoin.outPoint)
        awaitUntil {
          (it.body as? TransferAmountBodyModel)?.amountModel?.secondaryAmount == exceedsUnlocked
        }.bottomSheetModel.shouldBeNull()
        cancelAndIgnoreRemainingEvents()
      }
    }

    test("with every coin locked, any amount exceeds the unlocked balance and Send Max is hidden") {
      frozenOutPointsReader.freeze(unlockedCoin.outPoint, lockedCoin.outPoint)
      moneyCalculatorUiStateMachine.emitModel(amountBelowUnlockedBalance)

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          matching = { it.amountModel.secondaryAmount == exceedsUnlocked }
        ) {
          useSmartBar.shouldBeFalse()
          primaryButton.shouldBeDisabled()
          onAmountContextLineInfoClick.shouldNotBeNull()
        }
      }
    }

    test("with coin control off, locked coins don't change the screen") {
      coinControlFeatureFlag.setFlagValue(false)
      moneyCalculatorUiStateMachine.emitModel(amountAboveUnlockedBalance)

      stateMachine.test(props) {
        awaitBody<TransferAmountBodyModel> {
          toolbar.title.shouldBeInstanceOf<ToolbarTitleModel.Inline>().subtitle
            .shouldBe("\$16.67 available")
          amountModel.secondaryAmount.shouldBe("3.6 BTC")
          amountContextLineTreatment.shouldBe(LabelTreatment.Secondary)
          onAmountContextLineInfoClick.shouldBeNull()
          primaryButton.isEnabled.shouldBeTrue()
        }
        smartBarUiStateMachine.props.hasLockedCoins.shouldBeFalse()
      }
    }

    test("with no coins locked, the screen is unchanged") {
      frozenOutPointsReader.freeze()
      moneyCalculatorUiStateMachine.emitModel(amountAboveFullBalance)

      stateMachine.test(props) {
        awaitBody<TransferAmountBodyModel> {
          amountModel.secondaryAmount.shouldBe("Amount exceeds available balance")
          onAmountContextLineInfoClick.shouldBeNull()
        }
        smartBarUiStateMachine.props.hasLockedCoins.shouldBeFalse()
      }
    }

    test("if locked coins can't be read, the screen uses the full balance") {
      frozenOutPointsReader.result = Err(Error("couldn't read"))
      moneyCalculatorUiStateMachine.emitModel(amountAboveUnlockedBalance)

      stateMachine.test(props) {
        awaitUntilBody<TransferAmountBodyModel>(
          // Continue waits for the read, and a failed read counts as read.
          matching = { it.primaryButton.isEnabled }
        ) {
          amountModel.secondaryAmount.shouldBe("3.6 BTC")
          onAmountContextLineInfoClick.shouldBeNull()
        }
        cancelAndIgnoreRemainingEvents()
      }
    }

    test("Send Max waits for locked coins to be read") {
      frozenOutPointsReader.holdUpdates()
      moneyCalculatorUiStateMachine.emitModel(amountBelowUnlockedBalance)

      stateMachine.test(props) {
        awaitBody<TransferAmountBodyModel> {
          primaryButton.shouldBeDisabled()
        }
        smartBarUiStateMachine.props.onSendMaxClick()
        onContinueClickCalls.expectNoEvents()

        frozenOutPointsReader.freeze()
        awaitUntilBody<TransferAmountBodyModel>(matching = { it.primaryButton.isEnabled })
        smartBarUiStateMachine.props.onSendMaxClick()
        onContinueClickCalls.awaitItem().sendAmount.shouldBe(SendAll)
        cancelAndIgnoreRemainingEvents()
      }
    }

    test("Continue stays disabled until locked coins are read") {
      frozenOutPointsReader.freeze()
      moneyCalculatorUiStateMachine.emitModel(amountBelowUnlockedBalance)

      stateMachine.test(props) {
        // The first model is built before the locks are read.
        awaitBody<TransferAmountBodyModel> {
          amountModel.secondaryAmount.shouldBe("1.5 BTC")
          primaryButton.shouldBeDisabled()
          primaryButton.onClick()
        }

        awaitUntilBody<TransferAmountBodyModel>(matching = { it.primaryButton.isEnabled }) {
          primaryButton.onClick()
        }
        // Only the click after the read continues.
        onContinueClickCalls.awaitItem().sendAmount
          .shouldBe(ExactAmount(BitcoinMoney.btc(1.5)))
        cancelAndIgnoreRemainingEvents()
      }
    }

    test("the sell flow doesn't check the unlocked balance") {
      moneyCalculatorUiStateMachine.emitModel(
        defaultMoneyCalculatorModel.copy(
          primaryAmount = FiatMoney.usd(2.0),
          secondaryAmount = BitcoinMoney.btc(0.6)
        )
      )

      stateMachine.test(sellProps) {
        awaitBody<TransferAmountBodyModel> {
          onAmountContextLineInfoClick.shouldBeNull()
          primaryButton.isEnabled.shouldBeTrue()
        }
      }
    }
  }

})
