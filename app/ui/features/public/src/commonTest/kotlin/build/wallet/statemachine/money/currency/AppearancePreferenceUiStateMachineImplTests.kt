package build.wallet.statemachine.money.currency

import androidx.compose.runtime.Composable
import app.cash.turbine.plusAssign
import bitkey.ui.framework.StringResourceProvider
import build.wallet.analytics.events.EventTrackerMock
import build.wallet.analytics.v1.Action.ACTION_APP_BITCOIN_DISPLAY_PREFERENCE_CHANGE
import build.wallet.analytics.v1.Action.ACTION_APP_FIAT_CURRENCY_PREFERENCE_CHANGE
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.HideHomeActionsFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.inappsecurity.HideBalancePreferenceFake
import build.wallet.money.currency.FiatCurrenciesServiceFake
import build.wallet.money.currency.GBP
import build.wallet.money.currency.USD
import build.wallet.money.display.BitcoinDisplayPreferenceRepositoryFake
import build.wallet.money.display.BitcoinDisplayUnit
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryFake
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.platform.device.DeviceInfoProviderMock
import build.wallet.platform.device.DevicePlatform
import build.wallet.pricechart.BitcoinPriceCardPreferenceFake
import build.wallet.pricechart.ChartRange
import build.wallet.pricechart.ChartRangePreferenceFake
import build.wallet.pricechart.HomeActionVisibilityPreferenceFake
import build.wallet.statemachine.core.test
import build.wallet.statemachine.money.currency.MoneyHomeHeroAction.Buy
import build.wallet.statemachine.money.currency.MoneyHomeHeroAction.Receive
import build.wallet.statemachine.money.currency.MoneyHomeHeroAction.Sell
import build.wallet.statemachine.money.currency.MoneyHomeHeroAction.Send
import build.wallet.statemachine.pricechart.TimeScaleListFormModel
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilScreenWithBody
import build.wallet.statemachine.ui.awaitUntilSheet
import build.wallet.ui.theme.ThemePreferenceServiceFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.jetbrains.compose.resources.StringResource

class AppearancePreferenceUiStateMachineImplTests : FunSpec({
  val bitcoinDisplayPreferenceRepository = BitcoinDisplayPreferenceRepositoryFake()
  val fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryFake()
  val currencyConverter = CurrencyConverterFake()
  val eventTracker = EventTrackerMock(turbines::create)
  val fiatCurrenciesService = FiatCurrenciesServiceFake()
  val moneyDisplayFormatter = MoneyDisplayFormatterFake
  val hideBalancePreference = HideBalancePreferenceFake()
  val bitcoinPriceCardPreference = BitcoinPriceCardPreferenceFake()
  val homeActionVisibilityPreference = HomeActionVisibilityPreferenceFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val hideHomeActionsFeatureFlag = HideHomeActionsFeatureFlag(featureFlagDao)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val themePreferenceService = ThemePreferenceServiceFake()
  val chartTimeScalePreference = ChartRangePreferenceFake()
  val deviceInfoProvider = DeviceInfoProviderMock()
  val stringResourceProvider = object : StringResourceProvider {
    @Composable
    override fun getString(resourceId: StringResource): String {
      return resourceId.key
    }
  }
  val stateMachine = AppearancePreferenceUiStateMachineImpl(
    bitcoinDisplayPreferenceRepository = bitcoinDisplayPreferenceRepository,
    fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
    eventTracker = eventTracker,
    currencyConverter = currencyConverter,
    fiatCurrenciesService = fiatCurrenciesService,
    moneyDisplayFormatter = moneyDisplayFormatter,
    hideBalancePreference = hideBalancePreference,
    bitcoinPriceCardPreference = bitcoinPriceCardPreference,
    homeActionVisibilityPreference = homeActionVisibilityPreference,
    hideHomeActionsFeatureFlag = hideHomeActionsFeatureFlag,
    bitcoinWalletService = bitcoinWalletService,
    themePreferenceService = themePreferenceService,
    chartRangePreference = chartTimeScalePreference,
    stringResourceProvider = stringResourceProvider,
    deviceInfoProvider = deviceInfoProvider
  )

  val onBackCalls = turbines.create<Unit>("onBack calls")
  val props = AppearancePreferenceProps(onBack = { onBackCalls += Unit })

  beforeTest {
    bitcoinDisplayPreferenceRepository.clear()
    fiatCurrencyPreferenceRepository.clear()
    currencyConverter.reset()
    fiatCurrenciesService.reset()
    hideBalancePreference.reset()
    bitcoinPriceCardPreference.clear()
    homeActionVisibilityPreference.clear()
    bitcoinWalletService.reset()
    deviceInfoProvider.reset()
    featureFlagDao.reset()
    hideHomeActionsFeatureFlag.setFlagValue(true)
  }

  test("update fiat currency preference") {
    fiatCurrenciesService.allFiatCurrencies.value = listOf(USD, GBP)

    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        onSectionSelected(AppearanceSection.CURRENCY)
      }

      awaitUntilBody<AppearancePreferenceBodyModel>(
        matching = { it.selectedSection == AppearanceSection.CURRENCY }
      ) {
        selectedSection.shouldBe(AppearanceSection.CURRENCY)
        moneyHomeHero.isHidden.shouldBeFalse()
        moneyHomeHero.primaryAmount.shouldBe("$0.00")
        moneyHomeHero.secondaryAmount.shouldBe("₿0")
        fiatCurrencyPreferenceString.shouldBe("USD")
        onFiatCurrencyPreferenceClick()
      }

      awaitBody<FiatCurrencyListFormModel> {
        selectedCurrency.shouldBe(USD)
        currencyList.shouldContainExactly(USD, GBP)
        onCurrencySelection(GBP)
      }

      eventTracker.eventCalls.awaitItem().action.shouldBe(ACTION_APP_FIAT_CURRENCY_PREFERENCE_CHANGE)

      awaitUntilBody<AppearancePreferenceBodyModel>(
        matching = {
          // Wait for the fiat currency preference to be updated, which might or might not happen
          // in the next model.
          it.fiatCurrencyPreferenceString == "GBP"
        }
      ) {
        moneyHomeHero.isHidden.shouldBeFalse()
        moneyHomeHero.primaryAmount.shouldBe("£0.00")
        moneyHomeHero.secondaryAmount.shouldBe("₿0")
        fiatCurrencyPreferenceString.shouldBe("GBP")
        selectedSection.shouldBe(AppearanceSection.CURRENCY)
      }
    }
  }

  test("update home action visibility preferences") {
    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        isBuyVisible.shouldBe(true)
        isSellVisible.shouldBe(true)
        moneyHomeHero.actions.shouldContainExactly(Buy, Sell, Send, Receive)
        onBuyVisibilityChanged(false)
        onSellVisibilityChanged(false)
      }

      awaitUntilBody<AppearancePreferenceBodyModel>(
        matching = { !it.isBuyVisible && !it.isSellVisible }
      ) {
        isBuyVisible.shouldBe(false)
        isSellVisible.shouldBe(false)
        moneyHomeHero.actions.shouldContainExactly(Send, Receive)
      }
    }
  }

  test("home preview shows three actions when only Sell is hidden") {
    homeActionVisibilityPreference.setSellVisible(false)

    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitUntilBody<AppearancePreferenceBodyModel>(
        matching = { !it.isSellVisible }
      ) {
        isBuyVisible.shouldBe(true)
        moneyHomeHero.actions.shouldContainExactly(Buy, Send, Receive)
      }
    }
  }

  test("hides home action toggles and preview actions without money movement actions") {
    val liteProps = AppearancePreferenceProps(
      onBack = { onBackCalls += Unit },
      hasMoneyMovementActions = false
    )
    stateMachine.test(liteProps) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        showHomeActionToggles.shouldBe(false)
        moneyHomeHero.actions.shouldBeEmpty()
      }
    }
  }

  test("hides home action toggles and shows Buy and Sell when the flag is off") {
    hideHomeActionsFeatureFlag.setFlagValue(false)
    homeActionVisibilityPreference.setBuyVisible(false)
    homeActionVisibilityPreference.setSellVisible(false)

    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        showHomeActionToggles.shouldBe(false)
        isBuyVisible.shouldBe(true)
        isSellVisible.shouldBe(true)
        moneyHomeHero.actions.shouldContainExactly(Buy, Sell, Send, Receive)
      }
    }
  }

  test("update chart history preference") {
    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        onDefaultTimeScalePreferenceClick()
      }

      awaitBody<TimeScaleListFormModel> {
        onTimeScaleSelection(ChartRange.WEEK)
      }

      awaitBody<AppearancePreferenceBodyModel> {
        defaultTimeScalePreferenceString.shouldBe("chart_history_label_week")
      }

      chartTimeScalePreference.get().value.shouldBe(ChartRange.WEEK)
    }
  }

  test("theme selection sheet closes when onBack is called") {
    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      // Open theme selection
      awaitBody<AppearancePreferenceBodyModel> {
        onThemePreferenceClick()
      }

      awaitUntilSheet<ThemeSelectionBodyModel> {
        onBack.shouldNotBeNull().invoke()
      }

      // Verify we're back to main appearance preference screen without bottom sheet
      awaitUntilScreenWithBody<AppearancePreferenceBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      )
    }
  }

  test("dismissing fiat currency sheet preserves selected section") {
    fiatCurrenciesService.allFiatCurrencies.value = listOf(USD, GBP)

    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        selectedSection.shouldBe(AppearanceSection.DISPLAY)
        onSectionSelected(AppearanceSection.CURRENCY)
      }

      awaitBody<AppearancePreferenceBodyModel> {
        selectedSection.shouldBe(AppearanceSection.CURRENCY)
        onFiatCurrencyPreferenceClick()
      }

      awaitBody<FiatCurrencyListFormModel> {
        onClose()
      }

      awaitBody<AppearancePreferenceBodyModel> {
        selectedSection.shouldBe(AppearanceSection.CURRENCY)
      }
    }
  }

  test("dismissing bitcoin display unit sheet preserves selected section") {
    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        selectedSection.shouldBe(AppearanceSection.DISPLAY)
        onSectionSelected(AppearanceSection.CURRENCY)
      }

      awaitBody<AppearancePreferenceBodyModel> {
        selectedSection.shouldBe(AppearanceSection.CURRENCY)
        onBitcoinDisplayPreferenceClick()
      }

      awaitItem().also { screenModel ->
        screenModel.bottomSheetModel.shouldNotBeNull().onClosed()
      }

      awaitUntilBody<AppearancePreferenceBodyModel>(
        matching = { it.selectedSection == AppearanceSection.CURRENCY }
      ) {
        selectedSection.shouldBe(AppearanceSection.CURRENCY)
      }
    }
  }

  test("selecting bitcoin display unit closes sheet and updates preference") {
    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        onSectionSelected(AppearanceSection.CURRENCY)
      }

      awaitBody<AppearancePreferenceBodyModel> {
        selectedSection.shouldBe(AppearanceSection.CURRENCY)
        bitcoinDisplayPreferenceString.shouldBe("BTC")
        onBitcoinDisplayPreferenceClick()
      }

      awaitUntilSheet<BitcoinDisplayUnitSelectionBodyModel> {
        onSelectUnit(BitcoinDisplayUnit.Satoshi)
      }

      eventTracker.eventCalls.awaitItem().action.shouldBe(ACTION_APP_BITCOIN_DISPLAY_PREFERENCE_CHANGE)

      awaitUntilBody<AppearancePreferenceBodyModel>(
        matching = { it.bitcoinDisplayPreferenceString == "₿" }
      ) {
        bitcoinDisplayPreferenceString.shouldBe("₿")
        selectedSection.shouldBe(AppearanceSection.CURRENCY)
      }
    }
  }

  test("hero draws a standard iPhone on other devices") {
    deviceInfoProvider.devicePlatformValue = DevicePlatform.IOS
    deviceInfoProvider.deviceModelValue = "iPhone18,1"

    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        moneyHomeHero.iPhoneDuo.shouldBeNull()
      }
    }
  }

  test("hero draws an iPhone Duo on the Duo, folded until toggled") {
    deviceInfoProvider.devicePlatformValue = DevicePlatform.IOS
    deviceInfoProvider.deviceModelValue = "iPhone19,4"

    stateMachine.test(props) {
      // loading theme
      awaitBody<AppearancePreferenceBodyModel>()

      awaitBody<AppearancePreferenceBodyModel> {
        val duo = moneyHomeHero.iPhoneDuo.shouldNotBeNull()
        duo.isUnfolded.shouldBeFalse()
        duo.onToggleFold()
      }

      awaitUntilBody<AppearancePreferenceBodyModel>(
        matching = { it.moneyHomeHero.iPhoneDuo?.isUnfolded == true }
      ) {
        moneyHomeHero.iPhoneDuo.shouldNotBeNull().isUnfolded.shouldBeTrue()
      }
    }
  }
})
