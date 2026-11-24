package bitkey.ui.screens.demo

import bitkey.ui.framework.test
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.LoggedOutCustomElectrumServerFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.statemachine.ui.awaitBody
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class DemoModeDisabledScreenPresenterTests : FunSpec({
  val featureFlagDao = FeatureFlagDaoFake()
  val loggedOutCustomElectrumServerFeatureFlag =
    LoggedOutCustomElectrumServerFeatureFlag(featureFlagDao)
  val presenter = DemoModeDisabledScreenPresenter(loggedOutCustomElectrumServerFeatureFlag)

  beforeTest {
    featureFlagDao.reset()
  }

  test("custom electrum server entry point hidden when flag is off") {
    presenter.test(DemoModeDisabledScreen) {
      awaitBody<EnableDemoModeBodyModel> {
        onCustomElectrumServerClick.shouldBeNull()
      }
    }
  }

  test("custom electrum server entry point navigates to settings when flag is on") {
    loggedOutCustomElectrumServerFeatureFlag.setFlagValue(true)

    presenter.test(DemoModeDisabledScreen) { navigator ->
      awaitBody<EnableDemoModeBodyModel> {
        onCustomElectrumServerClick.shouldNotBeNull().invoke()
      }

      navigator.goToCalls.awaitItem().shouldBe(LoggedOutCustomElectrumServerScreen)
    }
  }

  test("demo mode toggle still navigates to code entry") {
    presenter.test(DemoModeDisabledScreen) { navigator ->
      awaitBody<EnableDemoModeBodyModel> {
        onSwitchCheckedChange(true)
      }

      navigator.goToCalls.awaitItem().shouldBe(DemoModeCodeEntryScreen)
    }
  }
})
