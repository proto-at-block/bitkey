package build.wallet.statemachine.status

import bitkey.ui.framework.test
import build.wallet.availability.AppFunctionalityServiceFake
import build.wallet.availability.AppFunctionalityStatus.LimitedFunctionality
import build.wallet.availability.BitcoinNetworkUnreachable
import build.wallet.bitcoin.sync.ElectrumConfigServiceFake
import build.wallet.bitcoin.sync.ElectrumServerPreferenceValue
import build.wallet.bitcoin.sync.OnElectrumServerPreferenceValueMock
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.settings.full.electrum.SetElectrumServerProps
import build.wallet.statemachine.settings.full.electrum.SetElectrumServerUiStateMachine
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.statemachine.ui.clickSecondaryButton
import build.wallet.time.ClockFake
import build.wallet.time.DateTimeFormatterMock
import build.wallet.time.TimeZoneProviderMock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class AppFunctionalityStatusScreenPresenterTests : FunSpec({
  val appFunctionalityService = AppFunctionalityServiceFake()
  val electrumConfigService = ElectrumConfigServiceFake()
  val presenter = AppFunctionalityStatusScreenPresenter(
    appFunctionalityService = appFunctionalityService,
    dateTimeFormatter = DateTimeFormatterMock(),
    timeZoneProvider = TimeZoneProviderMock(),
    clock = ClockFake(),
    electrumConfigService = electrumConfigService,
    setElectrumServerUiStateMachine = object : SetElectrumServerUiStateMachine,
      ScreenStateMachineMock<SetElectrumServerProps>("set-electrum-server") {}
  )
  val screen = AppFunctionalityStatusScreen(originScreen = null)

  fun bitcoinNetworkUnreachable(usingCustomServer: Boolean) =
    LimitedFunctionality(
      cause = BitcoinNetworkUnreachable(usingCustomServer = usingCustomServer, lastSyncTime = null)
    )

  beforeTest {
    appFunctionalityService.reset()
    electrumConfigService.reset()
  }

  test("default server explains the outage without server actions") {
    appFunctionalityService.status.value = bitcoinNetworkUnreachable(usingCustomServer = false)

    presenter.test(screen) {
      awaitBody<AppFunctionalityStatusBodyModel> {
        header?.headline.shouldBe("We're having trouble reaching the Bitcoin network.")
        header?.sublineModel?.string.shouldBe(
          "Your balance may be out of date until we reconnect. Your funds are safe."
        )
        primaryButton.shouldBeNull()
        secondaryButton.shouldBeNull()
      }
    }
  }

  test("custom server offers to edit the server") {
    electrumConfigService.electrumServerPreference.value = OnElectrumServerPreferenceValueMock
    appFunctionalityService.status.value = bitcoinNetworkUnreachable(usingCustomServer = true)

    presenter.test(screen) { navigator ->
      awaitBody<AppFunctionalityStatusBodyModel> {
        header?.headline.shouldBe("We can't reach the Bitcoin network through your server.")
        header?.sublineModel?.string.shouldBe(
          "Make sure your server is running, then try again. Your funds are safe."
        )
        primaryButton.shouldNotBeNull().text.shouldBe("Edit server")
        secondaryButton.shouldNotBeNull().text.shouldBe("Use Bitkey's default server")
        clickPrimaryButton()
      }

      // Closing the editor goes back to the sheet.
      awaitBodyMock<SetElectrumServerProps> { onClose() }
      awaitBody<AppFunctionalityStatusBodyModel> { clickPrimaryButton() }

      awaitBodyMock<SetElectrumServerProps> {
        currentElectrumServerDetails.shouldBe(
          OnElectrumServerPreferenceValueMock.server.electrumServerDetails
        )
        onSetServer()
      }

      navigator.exitCalls.awaitItem()
    }
  }

  test("custom server can switch back to the default server") {
    electrumConfigService.electrumServerPreference.value = OnElectrumServerPreferenceValueMock
    appFunctionalityService.status.value = bitcoinNetworkUnreachable(usingCustomServer = true)

    presenter.test(screen) { navigator ->
      awaitBody<AppFunctionalityStatusBodyModel> { clickSecondaryButton() }

      navigator.exitCalls.awaitItem()
      electrumConfigService.electrumServerPreference.value
        .shouldBeInstanceOf<ElectrumServerPreferenceValue.Off>()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a failed switch to the default server keeps the sheet open") {
    electrumConfigService.electrumServerPreference.value = OnElectrumServerPreferenceValueMock
    electrumConfigService.disableCustomElectrumServerError = Error("simulated write failure")
    appFunctionalityService.status.value = bitcoinNetworkUnreachable(usingCustomServer = true)

    presenter.test(screen) { navigator ->
      awaitBody<AppFunctionalityStatusBodyModel> { clickSecondaryButton() }

      navigator.exitCalls.expectNoEvents()
      electrumConfigService.electrumServerPreference.value
        .shouldBeInstanceOf<ElectrumServerPreferenceValue.On>()
      cancelAndIgnoreRemainingEvents()
    }
  }
})
