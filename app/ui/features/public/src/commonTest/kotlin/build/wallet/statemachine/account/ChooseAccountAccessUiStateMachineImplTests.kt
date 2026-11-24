package build.wallet.statemachine.account

import app.cash.turbine.plusAssign
import bitkey.ui.framework.NavigatorModelFake
import bitkey.ui.framework.NavigatorPresenterFake
import bitkey.ui.screens.demo.DemoModeDisabledScreen
import build.wallet.coroutines.turbine.turbines
import build.wallet.emergencyexitkit.EmergencyExitKitAssociation
import build.wallet.emergencyexitkit.EmergencyExitKitDataProviderFake
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.OrphanedKeyRecoveryFeatureFlag
import build.wallet.feature.flags.SoftwareWalletIsEnabledFeatureFlag
import build.wallet.feature.flags.WipeHardwareLoggedOutFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.keybox.KeyboxDaoMock
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.platform.config.AppVariant
import build.wallet.platform.device.DeviceInfoProviderMock
import build.wallet.platform.web.InAppBrowserNavigatorMock
import build.wallet.recovery.OrphanedKeyDetectionServiceMock
import build.wallet.recovery.OrphanedKeyRecoveryServiceMock
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.account.create.CreateAccountOptionsModel
import build.wallet.statemachine.account.create.CreateSoftwareWalletProps
import build.wallet.statemachine.account.create.CreateSoftwareWalletUiStateMachine
import build.wallet.statemachine.core.InAppBrowserModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.dev.DebugMenuScreen
import build.wallet.statemachine.settings.full.device.wipedevice.WipingDeviceProps
import build.wallet.statemachine.settings.full.device.wipedevice.WipingDeviceUiStateMachine
import build.wallet.statemachine.settings.full.feedback.FeedbackUiProps
import build.wallet.statemachine.settings.full.feedback.FeedbackUiStateMachine
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.time.DateTimeFormatterMock
import build.wallet.time.TimeZoneProviderMock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf

class ChooseAccountAccessUiStateMachineImplTests : FunSpec({

  val emergencyExitKitDataProvider = EmergencyExitKitDataProviderFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val softwareWalletIsEnabledFeatureFlag = SoftwareWalletIsEnabledFeatureFlag(featureFlagDao)
  val orphanedKeyRecoveryFeatureFlag = OrphanedKeyRecoveryFeatureFlag(featureFlagDao)
  val orphanedKeyDetectionService = OrphanedKeyDetectionServiceMock(turbines::create)
  val orphanedKeyRecoveryService = OrphanedKeyRecoveryServiceMock(turbines::create)
  val wipeHardwareLoggedOutFeatureFlag = WipeHardwareLoggedOutFeatureFlag(featureFlagDao)
  val wipingDeviceUiStateMachine = object : WipingDeviceUiStateMachine,
    ScreenStateMachineMock<WipingDeviceProps>(id = "wiping-device") {}
  val keyboxDao = KeyboxDaoMock(turbines::create)
  val createSoftwareWalletUiStateMachine = object : CreateSoftwareWalletUiStateMachine,
    ScreenStateMachineMock<CreateSoftwareWalletProps>(
      id = "create-software-wallet"
    ) {}
  val feedbackUiStateMachine = object : FeedbackUiStateMachine,
    ScreenStateMachineMock<FeedbackUiProps>(
      id = "feedback"
    ) {}
  val navigatorPresenter = NavigatorPresenterFake()
  val inAppBrowserNavigator = InAppBrowserNavigatorMock(turbines::create)

  fun buildStateMachine(appVariant: AppVariant) =
    ChooseAccountAccessUiStateMachineImpl(
      appVariant = appVariant,
      navigatorPresenter = navigatorPresenter,
      deviceInfoProvider = DeviceInfoProviderMock(),
      emergencyExitKitDataProvider = emergencyExitKitDataProvider,
      softwareWalletIsEnabledFeatureFlag = softwareWalletIsEnabledFeatureFlag,
      createSoftwareWalletUiStateMachine = createSoftwareWalletUiStateMachine,
      orphanedKeyDetectionService = orphanedKeyDetectionService,
      orphanedKeyRecoveryService = orphanedKeyRecoveryService,
      orphanedKeyRecoveryFeatureFlag = orphanedKeyRecoveryFeatureFlag,
      inAppBrowserNavigator = inAppBrowserNavigator,
      moneyDisplayFormatter = MoneyDisplayFormatterFake,
      feedbackUiStateMachine = feedbackUiStateMachine,
      wipeHardwareLoggedOutFeatureFlag = wipeHardwareLoggedOutFeatureFlag,
      wipingDeviceUiStateMachine = wipingDeviceUiStateMachine,
      dateTimeFormatter = DateTimeFormatterMock(),
      timeZoneProvider = TimeZoneProviderMock(),
      keyboxDao = keyboxDao
    )

  val stateMachine = buildStateMachine(appVariant = AppVariant.Development)

  val startRecoveryCalls = turbines.create<Unit>("startRecovery calls")
  val startLiteAccountCreationCalls = turbines.create<Unit>("startLiteAccountCreation calls")
  val startEmergencyExitRecoveryCalls =
    turbines.create<Unit>("startEmergencyExitRecovery calls")
  val onCreateFullAccountCalls = turbines.create<Unit>("onCreateFullAccount calls")

  val props = ChooseAccountAccessUiProps(
    onStartRecovery = { startRecoveryCalls.add(Unit) },
    onStartLiteAccountCreation = { startLiteAccountCreationCalls.add(Unit) },
    onStartEmergencyExitRecovery = { startEmergencyExitRecoveryCalls.add(Unit) },
    onSoftwareWalletCreated = {},
    onCreateFullAccount = { onCreateFullAccountCalls += Unit }
  )

  beforeTest {
    emergencyExitKitDataProvider.reset()
    featureFlagDao.reset()
    orphanedKeyDetectionService.reset()
    orphanedKeyRecoveryService.reset()
    keyboxDao.reset()
    inAppBrowserNavigator.reset()
  }

  test("initial state") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel>()
    }
  }

  test("create full account") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        buttons.first().shouldNotBeNull().onClick()
      }

      onCreateFullAccountCalls.awaitItem()
    }
  }

  test("create lite account") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        buttons[1].shouldNotBeNull().onClick()
      }

      awaitBody<AccountAccessMoreOptionsFormBodyModel> {
        onBeTrustedContactClick()
      }

      startLiteAccountCreationCalls.awaitItem()
    }
  }

  test("recover wallet") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        buttons[1].shouldNotBeNull().onClick()
      }

      awaitBody<AccountAccessMoreOptionsFormBodyModel> {
        onRestoreYourWalletClick()
      }

      startRecoveryCalls.awaitItem()
    }
  }

  test("customer more options does not offer EEK before recovery fails") {
    buildStateMachine(AppVariant.Customer).test(props) {
      awaitBody<ChooseAccountAccessModel> { buttons[1].onClick() }
      awaitBody<AccountAccessMoreOptionsFormBodyModel> {
        mainContentList.filterIsInstance<FormMainContentModel.ListGroup>()
          .flatMap { it.listGroupModel.items }
          .map { it.title }
          .shouldNotContain("Leave Bitkey Wallet")
      }
    }
  }

  test("terms of service link opens in-app browser") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        legalNotice.linkedSubstrings
          .first { legalNotice.string.substring(it.range) == "Terms of Service" }
          .onClick()
      }

      awaitBody<InAppBrowserModel> {
        open()
      }

      inAppBrowserNavigator.onOpenCalls.awaitItem()
        .shouldBe("https://bitkey.world/legal/terms-of-service")

      inAppBrowserNavigator.onCloseCallback.shouldNotBeNull().invoke()

      awaitBody<ChooseAccountAccessModel>()
    }
  }

  test("privacy notice link opens in-app browser") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        legalNotice.linkedSubstrings
          .first { legalNotice.string.substring(it.range) == "Privacy Notice" }
          .onClick()
      }

      awaitBody<InAppBrowserModel> {
        open()
      }

      inAppBrowserNavigator.onOpenCalls.awaitItem()
        .shouldBe("https://bitkey.world/legal/privacy-notice")

      inAppBrowserNavigator.onCloseCallback.shouldNotBeNull().invoke()

      awaitBody<ChooseAccountAccessModel>()
    }
  }

  context("software wallet flag is on") {
    softwareWalletIsEnabledFeatureFlag.setFlagValue(true)

    test("create hardware and software wallet options are shown") {
      stateMachine.test(props) {
        awaitBody<ChooseAccountAccessModel> {
          buttons[0].shouldNotBeNull().onClick()
        }

        awaitBody<CreateAccountOptionsModel>()
      }
    }
  }

  test("Emergency Exit Kit recovery button shows in EEK builds") {
    emergencyExitKitDataProvider.eekAssociation = EmergencyExitKitAssociation.EekBuild

    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        buttons[1].shouldNotBeNull().onClick()
      }

      awaitBody<EmergencyAccountAccessMoreOptionsFormBodyModel> {
        onRestoreEmergencyExitKit()
      }

      startEmergencyExitRecoveryCalls.awaitItem()
    }
  }

  test("shows debug menu in development build") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        onLogoClick()
      }
      awaitBody<NavigatorModelFake> {
        initialScreen.shouldBe(DebugMenuScreen)
        onExit()
      }

      awaitBody<ChooseAccountAccessModel>()
    }
  }

  test("shows demo mode in customer build") {
    val customerStateMachine = buildStateMachine(AppVariant.Customer)
    customerStateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        onLogoClick()
      }
      awaitBody<NavigatorModelFake> {
        initialScreen.shouldBe(DemoModeDisabledScreen)
        onExit()
      }
      awaitBody<ChooseAccountAccessModel>()
    }
  }

  test("EEK disabled paths") {
    emergencyExitKitDataProvider.eekAssociation = EmergencyExitKitAssociation.EekBuild

    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        buttons[0].shouldNotBeNull().onClick()
      }
      awaitItem().should {
        it.alertModel.shouldNotBeNull()
        it.body.shouldBeTypeOf<ChooseAccountAccessModel>()
          .buttons[1].onClick()
      }
      awaitBody<EmergencyAccountAccessMoreOptionsFormBodyModel> {
        onRestoreEmergencyExitKit()
      }
      startEmergencyExitRecoveryCalls.awaitItem()
    }
  }

  test("Wipe device disabled by default") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        buttons[1].shouldNotBeNull().onClick()
      }

      awaitBody<AccountAccessMoreOptionsFormBodyModel> {
        onResetExistingDevice.shouldBeNull()
      }
    }
  }

  test("wipe existing device") {
    wipeHardwareLoggedOutFeatureFlag.setFlagValue(true)
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        buttons[1].shouldNotBeNull().onClick()
      }

      awaitBody<AccountAccessMoreOptionsFormBodyModel> {
        onResetExistingDevice.shouldNotBeNull().invoke()
      }

      awaitBodyMock<WipingDeviceProps> {
        fullAccount.shouldBeNull()
      }
    }
  }

  test("contact us option is shown") {
    stateMachine.test(props) {
      awaitBody<ChooseAccountAccessModel> {
        buttons[1].shouldNotBeNull().onClick()
      }

      awaitBody<AccountAccessMoreOptionsFormBodyModel> {
        onCustomerSupportClick()
      }

      awaitBodyMock<FeedbackUiProps> {
        onBack()
      }

      awaitBody<AccountAccessMoreOptionsFormBodyModel>()
    }
  }
}
)
