package build.wallet.ui.app.money.currency

import app.cash.paparazzi.DeviceConfig
import build.wallet.kotest.paparazzi.IPHONE_DUO_FOLDED
import build.wallet.kotest.paparazzi.IPHONE_DUO_UNFOLDED
import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.statemachine.money.currency.AppearancePreferenceBodyModel
import build.wallet.statemachine.money.currency.AppearanceSection
import build.wallet.statemachine.money.currency.IPhoneDuoMockupModel
import build.wallet.statemachine.money.currency.MoneyHomeHeroAction
import build.wallet.statemachine.money.currency.MoneyHomeHeroModel
import build.wallet.statemachine.money.currency.moneyHomeHeroActions
import build.wallet.ui.model.render
import io.kotest.core.spec.style.FunSpec

class AppearancePreferenceFormSnapshots : FunSpec({
  // light-mode appearance snapshots have a small, repeatable Linux CI rendering drift
  // beyond the shared default threshold.
  val paparazzi = paparazziExtension(maxPercentDifference = 0.05)

  test("Appearance preference display tab") {
    paparazzi.snapshot {
      AppearancePreferenceBodyModel(
        onBack = {},
        moneyHomeHero = MoneyHomeHeroModel(
          primaryAmount = "$0",
          secondaryAmount = "0 sats",
          isHidden = false,
          isPriceGraphEnabled = false,
          selectedSection = AppearanceSection.DISPLAY
        ),
        fiatCurrencyPreferenceString = "USD",
        onFiatCurrencyPreferenceClick = {},
        bitcoinDisplayPreferenceString = "sats",
        isBitcoinPriceCardEnabled = false,
        isHideBalanceEnabled = false,
        onBitcoinDisplayPreferenceClick = {},
        onEnableHideBalanceChanged = {},
        onBitcoinPriceCardPreferenceClick = {},
        onThemePreferenceClick = {},
        themePreferenceString = "System",
        defaultTimeScalePreferenceString = "1D",
        onDefaultTimeScalePreferenceClick = {},
        selectedSection = AppearanceSection.DISPLAY,
        onSectionSelected = {}
      ).render()
    }
  }

  test("Appearance preference display tab with Buy and Sell hidden") {
    paparazzi.snapshot {
      displayTabModel(
        actions = moneyHomeHeroActions(isBuyVisible = false, isSellVisible = false),
        isBuyVisible = false,
        isSellVisible = false
      ).render()
    }
  }

  test("Appearance preference display tab with Sell hidden") {
    paparazzi.snapshot {
      displayTabModel(
        actions = moneyHomeHeroActions(isBuyVisible = true, isSellVisible = false),
        isSellVisible = false
      ).render()
    }
  }

  test("Appearance preference display tab without money movement actions") {
    paparazzi.snapshot {
      displayTabModel(
        actions = emptyList(),
        showHomeActionToggles = false
      ).render()
    }
  }

  test("Appearance preference currency tab BIP 177") {
    paparazzi.snapshot {
      AppearancePreferenceBodyModel(
        onBack = {},
        moneyHomeHero = MoneyHomeHeroModel(
          primaryAmount = "$0",
          secondaryAmount = "₿0",
          isHidden = false,
          isPriceGraphEnabled = true,
          selectedSection = AppearanceSection.CURRENCY
        ),
        fiatCurrencyPreferenceString = "USD",
        onFiatCurrencyPreferenceClick = {},
        bitcoinDisplayPreferenceString = "₿",
        isBitcoinPriceCardEnabled = false,
        isHideBalanceEnabled = false,
        onBitcoinDisplayPreferenceClick = {},
        onEnableHideBalanceChanged = {},
        onBitcoinPriceCardPreferenceClick = {},
        onThemePreferenceClick = {},
        themePreferenceString = "System",
        defaultTimeScalePreferenceString = "1D",
        onDefaultTimeScalePreferenceClick = {},
        selectedSection = AppearanceSection.CURRENCY,
        onSectionSelected = {}
      ).render()
    }
  }

  test("Appearance preference currency tab") {
    paparazzi.snapshot {
      AppearancePreferenceBodyModel(
        onBack = {},
        moneyHomeHero = MoneyHomeHeroModel(
          primaryAmount = "$0",
          secondaryAmount = "0 sats",
          isHidden = false,
          isPriceGraphEnabled = false,
          selectedSection = AppearanceSection.CURRENCY
        ),
        fiatCurrencyPreferenceString = "USD",
        onFiatCurrencyPreferenceClick = {},
        bitcoinDisplayPreferenceString = "sats",
        isBitcoinPriceCardEnabled = false,
        isHideBalanceEnabled = false,
        onBitcoinDisplayPreferenceClick = {},
        onEnableHideBalanceChanged = {},
        onBitcoinPriceCardPreferenceClick = {},
        onThemePreferenceClick = {},
        themePreferenceString = "System",
        defaultTimeScalePreferenceString = "1D",
        onDefaultTimeScalePreferenceClick = {},
        selectedSection = AppearanceSection.CURRENCY,
        onSectionSelected = {}
      ).render()
    }
  }

  test("Appearance preference privacy tab") {
    paparazzi.snapshot {
      AppearancePreferenceBodyModel(
        onBack = {},
        moneyHomeHero = MoneyHomeHeroModel(
          primaryAmount = "$0",
          secondaryAmount = "0 sats",
          isHidden = false,
          isPriceGraphEnabled = false,
          selectedSection = AppearanceSection.PRIVACY
        ),
        fiatCurrencyPreferenceString = "USD",
        onFiatCurrencyPreferenceClick = {},
        bitcoinDisplayPreferenceString = "sats",
        isBitcoinPriceCardEnabled = false,
        isHideBalanceEnabled = false,
        onBitcoinDisplayPreferenceClick = {},
        onEnableHideBalanceChanged = {},
        onBitcoinPriceCardPreferenceClick = {},
        onThemePreferenceClick = {},
        themePreferenceString = "System",
        defaultTimeScalePreferenceString = "1D",
        onDefaultTimeScalePreferenceClick = {},
        selectedSection = AppearanceSection.PRIVACY,
        onSectionSelected = {}
      ).render()
    }
  }

  test("Appearance preference display tab on folded iPhone Duo") {
    paparazzi.snapshot(deviceConfig = DeviceConfig.IPHONE_DUO_FOLDED) {
      iPhoneDuoAppearancePreference(
        isUnfolded = false,
        isPriceGraphEnabled = false,
        selectedSection = AppearanceSection.DISPLAY
      ).render()
    }
  }

  test("Appearance preference currency tab on folded iPhone Duo") {
    paparazzi.snapshot(deviceConfig = DeviceConfig.IPHONE_DUO_FOLDED) {
      iPhoneDuoAppearancePreference(
        isUnfolded = false,
        isPriceGraphEnabled = true,
        selectedSection = AppearanceSection.CURRENCY
      ).render()
    }
  }

  test("Appearance preference currency tab on unfolded iPhone Duo") {
    paparazzi.snapshot(deviceConfig = DeviceConfig.IPHONE_DUO_UNFOLDED) {
      iPhoneDuoAppearancePreference(
        isUnfolded = true,
        isPriceGraphEnabled = true,
        selectedSection = AppearanceSection.CURRENCY
      ).render()
    }
  }

  test("Appearance preference display tab on unfolded iPhone Duo") {
    paparazzi.snapshot(deviceConfig = DeviceConfig.IPHONE_DUO_UNFOLDED) {
      iPhoneDuoAppearancePreference(
        isUnfolded = true,
        isPriceGraphEnabled = true,
        selectedSection = AppearanceSection.DISPLAY
      ).render()
    }
  }
})

private fun iPhoneDuoAppearancePreference(
  isUnfolded: Boolean,
  isPriceGraphEnabled: Boolean,
  selectedSection: AppearanceSection,
) = AppearancePreferenceBodyModel(
  onBack = {},
  moneyHomeHero = MoneyHomeHeroModel(
    primaryAmount = "$0",
    secondaryAmount = "0 sats",
    isHidden = false,
    isPriceGraphEnabled = isPriceGraphEnabled,
    selectedSection = selectedSection,
    iPhoneDuo = IPhoneDuoMockupModel(isUnfolded = isUnfolded, onToggleFold = {})
  ),
  fiatCurrencyPreferenceString = "USD",
  onFiatCurrencyPreferenceClick = {},
  bitcoinDisplayPreferenceString = "sats",
  isBitcoinPriceCardEnabled = isPriceGraphEnabled,
  isHideBalanceEnabled = false,
  onBitcoinDisplayPreferenceClick = {},
  onEnableHideBalanceChanged = {},
  onBitcoinPriceCardPreferenceClick = {},
  onThemePreferenceClick = {},
  themePreferenceString = "System",
  defaultTimeScalePreferenceString = "1D",
  onDefaultTimeScalePreferenceClick = {},
  selectedSection = selectedSection,
  onSectionSelected = {}
)

private fun displayTabModel(
  actions: List<MoneyHomeHeroAction>,
  showHomeActionToggles: Boolean = true,
  isBuyVisible: Boolean = true,
  isSellVisible: Boolean = true,
) = AppearancePreferenceBodyModel(
  onBack = {},
  moneyHomeHero = MoneyHomeHeroModel(
    primaryAmount = "$0",
    secondaryAmount = "0 sats",
    isHidden = false,
    isPriceGraphEnabled = false,
    selectedSection = AppearanceSection.DISPLAY,
    actions = actions
  ),
  showHomeActionToggles = showHomeActionToggles,
  isBuyVisible = isBuyVisible,
  isSellVisible = isSellVisible,
  fiatCurrencyPreferenceString = "USD",
  onFiatCurrencyPreferenceClick = {},
  bitcoinDisplayPreferenceString = "sats",
  isBitcoinPriceCardEnabled = false,
  isHideBalanceEnabled = false,
  onBitcoinDisplayPreferenceClick = {},
  onEnableHideBalanceChanged = {},
  onBitcoinPriceCardPreferenceClick = {},
  onThemePreferenceClick = {},
  themePreferenceString = "System",
  defaultTimeScalePreferenceString = "1D",
  onDefaultTimeScalePreferenceClick = {},
  selectedSection = AppearanceSection.DISPLAY,
  onSectionSelected = {}
)
