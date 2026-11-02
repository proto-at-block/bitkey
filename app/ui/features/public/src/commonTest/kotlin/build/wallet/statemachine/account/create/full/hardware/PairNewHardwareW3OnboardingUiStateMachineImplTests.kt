package build.wallet.statemachine.account.create.full.hardware
import build.wallet.ui.model.toolbar.ToolbarTitleModel

import app.cash.turbine.plusAssign
import bitkey.account.AccountConfigServiceFake
import bitkey.account.HardwareType
import build.wallet.analytics.events.EventTrackerMock
import build.wallet.analytics.events.TrackedAction
import build.wallet.analytics.events.screen.context.PairHardwareEventTrackerScreenIdContext
import build.wallet.analytics.events.screen.id.PairHardwareEventTrackerScreenId
import build.wallet.analytics.v1.Action.*
import build.wallet.bitkey.auth.AppGlobalAuthKeyHwSignatureMock
import build.wallet.bitkey.auth.AppGlobalAuthPublicKeyMock
import build.wallet.bitkey.keybox.HwKeyBundleMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.firmware.HardwareUnlockInfoServiceFake
import build.wallet.nfc.NfcException
import build.wallet.nfc.transaction.PairingTransactionProviderFake
import build.wallet.nfc.transaction.PairingTransactionResponse
import build.wallet.nfc.transaction.PairingTransactionResponse.*
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.platform.device.DevicePlatform
import build.wallet.platform.device.DeviceInfoProviderMock
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.ScreenPresentationStyle.Modal
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormMainContentVerticalAlignment
import build.wallet.statemachine.core.form.FormScreenLayoutModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.nfc.NfcSessionUIStateMachine
import build.wallet.statemachine.nfc.NfcSessionUIStateMachineProps
import build.wallet.statemachine.send.hardwareconfirmation.HardwareConfirmationHelpBodyModel
import build.wallet.statemachine.settings.helpcenter.HelpCenterUiProps
import build.wallet.statemachine.settings.helpcenter.HelpCenterUiStateMachine
import build.wallet.ui.theme.Theme
import build.wallet.ui.theme.ThemePreference
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilScreenWithBody
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.icon.IconBackgroundType.Circle
import build.wallet.ui.model.icon.IconBackgroundType.Circle.CircleColor.Foreground10
import build.wallet.ui.model.icon.IconSize.Regular
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import okio.ByteString.Companion.encodeUtf8

/**
 * Tests for W3 hardware onboarding flow in PairNewHardwareUiStateMachine.
 * These tests verify the new two-tap W3 flow and hardware type detection/switching.
 */
// Large end-to-end coverage for the W3 onboarding flow; splitting would hurt cohesion.
@Suppress("LargeClass")
class PairNewHardwareW3OnboardingUiStateMachineImplTests : FunSpec({

  val eventTracker = EventTrackerMock(turbines::create)

  val pairingTransactionProvider = PairingTransactionProviderFake()

  val nfcSessionUIStateMachine =
    object : NfcSessionUIStateMachine,
      ScreenStateMachineMock<NfcSessionUIStateMachineProps<*>>("nfc") {}

  val helpCenterUiStateMachine =
    object : HelpCenterUiStateMachine,
      ScreenStateMachineMock<HelpCenterUiProps>("help-center") {}

  val appSessionManager = AppSessionManagerFake()
  val deviceInfoProvider = DeviceInfoProviderMock()
  val hardwareUnlockInfoService = HardwareUnlockInfoServiceFake()

  val accountConfigService = AccountConfigServiceFake()

  fun createStateMachine() =
    PairNewHardwareUiStateMachineImpl(
      eventTracker = eventTracker,
      pairingTransactionProvider = pairingTransactionProvider,
      nfcSessionUIStateMachine = nfcSessionUIStateMachine,
      helpCenterUiStateMachine = helpCenterUiStateMachine,
      appSessionManager = appSessionManager,
      deviceInfoProvider = deviceInfoProvider,
      hardwareUnlockInfoService = hardwareUnlockInfoService,
      accountConfigService = accountConfigService,
    )

  val onSuccessCalls = turbines.create<FingerprintEnrolled>("on success calls")

  val onExitCalls = turbines.create<Unit>("on exit calls")

  val sealedCsekMock = "sealedCsek".encodeUtf8()
  val sealedSsekMock = "sealedSsek".encodeUtf8()

  val fingerprintEnrolled = FingerprintEnrolled(
    appGlobalAuthKeyHwSignature = AppGlobalAuthKeyHwSignatureMock,
    keyBundle = HwKeyBundleMock,
    sealedCsek = sealedCsekMock,
    sealedSsek = sealedSsekMock,
    serial = "123",
    hardwareType = HardwareType.W1
  )

  val props = PairNewHardwareProps(
    request = PairNewHardwareProps.Request.Ready(
      appGlobalAuthPublicKey = AppGlobalAuthPublicKeyMock,
      onSuccess = onSuccessCalls::add
    ),
    screenPresentationStyle = Modal,
    onExit = {
      onExitCalls += Unit
    },
    segment = build.wallet.statemachine.account.create.full.OnboardingAppSegment.FullAccount,
    eventTrackerContext = PairHardwareEventTrackerScreenIdContext.ACCOUNT_CREATION,
    pairingContext = PairingContext.Onboarding
  )

  beforeTest {
    accountConfigService.reset()
    appSessionManager.reset()
    appSessionManager.currentSessionId = "session-id"
    deviceInfoProvider.reset()
    hardwareUnlockInfoService.clear()
    pairingTransactionProvider.reset()
  }

  // W3 Onboarding Flow Tests

  test("W3 onboarding -- shows activation instructions V2 screen") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>().apply {
          eventTrackerScreenInfo.shouldNotBeNull()
            .eventTrackerScreenId
            .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
          header.headline.shouldBe("Set up your Bitkey")
          header.sublineModel.shouldNotBeNull().string.shouldBe(
            "Tap the fingerprint sensor to wake your device.\nScan your Bitkey with your phone to get started."
          )
          primaryButton.treatment.shouldBe(ButtonModel.Treatment.BitkeyInteraction)
          secondaryButton.shouldBe(null)
          toolbarTrailingIcon.shouldBe(Icon.Question)
          onToolbarTrailingClick.shouldNotBeNull()
        }
      }
    }
  }

  test("W3 onboarding -- tap intro sheet shows on Set up your Bitkey screen") {
    accountConfigService.setHardwareType(HardwareType.W3)
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>()
        bottomSheetModel.shouldNotBeNull()
          .body.shouldBeInstanceOf<TapBitkeyIntroSheetBodyModel>()
      }
    }
  }

  test("W3 onboarding -- tap intro sheet shows before hardware type is known") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>()
        bottomSheetModel.shouldNotBeNull()
          .body.shouldBeInstanceOf<TapBitkeyIntroSheetBodyModel>()
      }
    }
  }

  test("W3Upgrade context -- tap intro sheet does not show legacy no-screen fallback") {
    val w3StateMachine = createStateMachine()

    val w3UpgradeProps = props.copy(pairingContext = PairingContext.W3Upgrade)

    w3StateMachine.test(w3UpgradeProps) {
      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>()
        bottomSheetModel.shouldNotBeNull()
          .body.shouldBeInstanceOf<TapBitkeyIntroSheetBodyModel>()
          .secondaryButton.shouldBeNull()
      }
    }
  }

  test("W3 onboarding -- tap intro sheet only shows once per onboarding session") {
    accountConfigService.setHardwareType(HardwareType.W3)
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitItem().apply {
        bottomSheetModel.shouldNotBeNull()
          .body.shouldBeInstanceOf<TapBitkeyIntroSheetBodyModel>()
          .primaryButton.shouldNotBeNull()
          .onClick()
      }
      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>()
        bottomSheetModel.shouldBeNull()
      }
    }

    w3StateMachine.test(props) {
      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>()
        bottomSheetModel.shouldBeNull()
      }
    }
  }

  test("W3 onboarding -- tap intro sheet shows again in a new app session") {
    accountConfigService.setHardwareType(HardwareType.W3)
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitItem().apply {
        bottomSheetModel.shouldNotBeNull()
          .body.shouldBeInstanceOf<TapBitkeyIntroSheetBodyModel>()
          .primaryButton.shouldNotBeNull()
          .onClick()
      }
      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>()
        bottomSheetModel.shouldBeNull()
      }
    }

    appSessionManager.currentSessionId = "new-session-id"

    w3StateMachine.test(props) {
      awaitUntilScreenWithBody<PairNewHardwareBodyModel>(
        matchingScreen = { it.bottomSheetModel?.body is TapBitkeyIntroSheetBodyModel }
      )
    }
  }

  test("W3 onboarding -- learn more from tap intro sheet shows full setup how it works help") {
    accountConfigService.setHardwareType(HardwareType.W3)
    deviceInfoProvider.devicePlatformValue = DevicePlatform.IOS
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitItem().apply {
        bottomSheetModel.shouldNotBeNull()
          .body.shouldBeInstanceOf<TapBitkeyIntroSheetBodyModel>()
          .header.shouldNotBeNull()
          .sublineModel.shouldBeInstanceOf<LabelModel.LinkSubstringModel>()
          .linkedSubstrings.single().onClick()
      }

      awaitUntilBody<FingerprintEnrollmentHelpBodyModel> {
        (toolbar?.title as? ToolbarTitleModel.Large).shouldNotBeNull().title.shouldBe("How it works")
        onBack.shouldNotBeNull().invoke()
      }

      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>()
        bottomSheetModel.shouldBeNull()
      }
    }
  }

  test("W3 onboarding -- no screen from tap intro sheet shows legacy activation flow and marks sheet seen") {
    accountConfigService.setHardwareType(HardwareType.W3)
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitItem().apply {
        bottomSheetModel.shouldNotBeNull()
          .body.shouldBeInstanceOf<TapBitkeyIntroSheetBodyModel>()
          .secondaryButton.shouldNotBeNull()
          .onClick()
      }

      val firstItemAfterNoScreen = awaitItem().apply {
        bottomSheetModel.shouldBeNull()
      }
      val firstScreenId = firstItemAfterNoScreen.body
        .shouldBeInstanceOf<PairNewHardwareBodyModel>()
        .eventTrackerScreenInfo.shouldNotBeNull()
        .eventTrackerScreenId

      val legacyActivationItem = when (firstScreenId) {
        PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2 -> awaitItem()
        PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS -> firstItemAfterNoScreen
        else -> error("Unexpected screen ID after no-screen selection: $firstScreenId")
      }

      legacyActivationItem.apply {
        bottomSheetModel.shouldBeNull()
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>().apply {
          eventTrackerScreenInfo.shouldNotBeNull()
            .eventTrackerScreenId
            .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS)
          header.headline.shouldBe("Wake your Bitkey device")
        }
      }
    }

    w3StateMachine.test(props) {
      awaitItem().apply {
        body.shouldBeInstanceOf<PairNewHardwareBodyModel>()
        bottomSheetModel.shouldBeNull()
      }
    }
  }

  test("W3 onboarding -- tapping continue goes directly to NFC with hardwareType W3") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap returns FingerprintEnrolled (hardware already has fingerprint)
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(fingerprintEnrolled)
      }

      // Should complete directly
      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_FINGERPRINT_COMPLETE))
      onSuccessCalls.awaitItem().shouldBe(fingerprintEnrolled)
    }
  }

  test("W3 onboarding -- activation instructions V2 does not show legacy no-screen button") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        secondaryButton.shouldBe(null)
      }
    }
  }

  test("W3 onboarding -- back from activation instructions V2 exits") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        onBack.shouldNotBeNull().invoke()
      }

      onExitCalls.awaitItem()
    }
  }

  test("W3 onboarding -- cancel from NFC returns to activation instructions V2") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onCancel()
      }

      // Cancel from NFC in W3 flow returns to activation instructions V2
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
      }
    }
  }

  // W3 Two-Tap Flow Tests

  test("W3 onboarding -- first NFC tap with FingerprintEnrollmentStarted shows Finished On Your Device screen") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      // Start at Let's get set up
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap - returns FingerprintEnrollmentStarted with W3 hardware
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W3))
      }

      // Should show "Finished on your device?" screen
      awaitItem().apply {
        themePreference.shouldBe(ThemePreference.System)
        body.shouldBeInstanceOf<CompleteTwoTapBodyModel>().apply {
          eventTrackerScreenInfo.shouldNotBeNull()
            .eventTrackerScreenId
            .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_COMPLETE_TWO_TAP)
          header.shouldBeNull()
          primaryButton?.text.shouldBe("Continue")
          formScreenLayout.shouldBe(
            FormScreenLayoutModel.LargeTitle(
              scrollable = false,
              mainContentVerticalAlignment = FormMainContentVerticalAlignment.CENTER
            )
          )
          toolbar.shouldNotBeNull().leadingAccessory.shouldBeInstanceOf<ToolbarAccessoryModel.IconAccessory>()
            .model.iconModel.apply {
              iconBackgroundType.shouldBe(Circle(circleSize = Regular, color = Foreground10))
              iconTint.shouldBeNull()
            }
          toolbar.shouldNotBeNull().trailingAccessory.shouldBeInstanceOf<ToolbarAccessoryModel.IconAccessory>()
            .model.iconModel.apply {
              iconBackgroundType.shouldBe(Circle(circleSize = Regular, color = Foreground10))
              iconTint.shouldBeNull()
            }
          }
      }
    }
  }

  test("W3 onboarding -- two-tap flow completes fingerprint enrollment") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      // Start at Let's get set up
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap - returns FingerprintEnrollmentStarted with W3 hardware
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W3))
      }

      // "Finished on your device?" screen - tap continue
      awaitBody<CompleteTwoTapBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_COMPLETE_TWO_TAP)
        onContinue()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_FINGERPRINT))

      // Second NFC tap - should carry W3 hardwareTypeOverride from first tap detection
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        config.hardwareTypeOverride.shouldBe(HardwareType.W3)
        onSuccess(fingerprintEnrolled)
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_FINGERPRINT_COMPLETE))

      // Flow completes
      onSuccessCalls.awaitItem().shouldBe(fingerprintEnrolled)
    }
  }

  test("W3 onboarding -- back from Finished On Your Device exits onboarding") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      // Start at activation instructions V2
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap - returns FingerprintEnrollmentStarted with W3 hardware
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W3))
      }

      // "Finished on your device?" screen - go back should exit onboarding
      awaitBody<CompleteTwoTapBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_COMPLETE_TWO_TAP)
        onBack.shouldNotBeNull().invoke()
      }

      // Should exit onboarding entirely
      onExitCalls.awaitItem()
    }
  }

  test("W3 onboarding -- FingerprintNotEnrolled shows Finished On Your Device screen") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      // Start at Let's get set up
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap - returns FingerprintNotEnrolled with W3 hardware (enrollment was started but incomplete)
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintNotEnrolled(hardwareType = HardwareType.W3))
      }

      // Should show "Finished on your device?" screen (W3 UI)
      awaitBody<CompleteTwoTapBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_COMPLETE_TWO_TAP)
        header.shouldBeNull()
      }
    }
  }

  // W3 How To Add Your Fingerprint Help Screen Tests

  test("W3 onboarding -- help button from Set up your Bitkey shows How To Add Fingerprint screen") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        onToolbarTrailingClick.shouldNotBeNull().invoke()
      }

      awaitBody<FormBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_FINGERPRINT_ENROLLMENT_HELP)
        (toolbar?.title as? ToolbarTitleModel.Large).shouldNotBeNull().title.shouldBe("How it works")
      }
    }
  }

  test("W3 onboarding -- back from How To Add Fingerprint returns to Set up your Bitkey screen") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        onToolbarTrailingClick.shouldNotBeNull().invoke()
      }

      awaitBody<FormBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_FINGERPRINT_ENROLLMENT_HELP)
        onBack.shouldNotBeNull().invoke()
      }

      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
      }
    }
  }

  test("W3 onboarding -- can continue flow after viewing How To Add Fingerprint help") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        onToolbarTrailingClick.shouldNotBeNull().invoke()
      }

      awaitBody<FormBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_FINGERPRINT_ENROLLMENT_HELP)
        onBack.shouldNotBeNull().invoke()
      }

      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W3))
      }

      awaitBody<CompleteTwoTapBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_COMPLETE_TWO_TAP)
        onContinue()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_FINGERPRINT))

      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(fingerprintEnrolled)
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_FINGERPRINT_COMPLETE))

      // Flow completes
      onSuccessCalls.awaitItem().shouldBe(fingerprintEnrolled)
    }
  }

  test("W3 onboarding -- How To Add Fingerprint screen has back button in toolbar that returns to setup screen") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        onToolbarTrailingClick.shouldNotBeNull().invoke()
      }

      awaitBody<FormBodyModel> {
        toolbar.shouldNotBeNull()
          .leadingAccessory.shouldNotBeNull()

        toolbar.shouldNotBeNull()
          .leadingAccessory.shouldNotBeNull()
          .shouldBeInstanceOf<ToolbarAccessoryModel.IconAccessory>()
          .model.onClick.invoke()
      }

      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
      }
    }
  }

  test("W3 onboarding -- help button from Finished On Your Device shows NFC troubleshooting help") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W3))
      }

      awaitBody<CompleteTwoTapBodyModel> {
        onHelpClick.shouldNotBeNull().invoke()
      }

      awaitBody<HardwareConfirmationHelpBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_FINGERPRINT_ENROLLMENT_HELP)
        eventTrackerShouldTrack.shouldBe(true)
        (toolbar?.title as? ToolbarTitleModel.Large).shouldNotBeNull().title.shouldBe("How it works")
      }
    }
  }

  test("W3 onboarding -- back from Finished On Your Device help returns to review screen") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W3))
      }

      awaitBody<CompleteTwoTapBodyModel> {
        onHelpClick.shouldNotBeNull().invoke()
      }

      awaitBody<HardwareConfirmationHelpBodyModel> {
        onBack.shouldNotBeNull().invoke()
      }

      awaitBody<CompleteTwoTapBodyModel> {
        header.shouldBeNull()
      }
    }
  }

  // Hardware Type Detection Tests

  test("expected W3 hardware type but detected W1 -- silently switches to legacy flow") {
    val w3StateMachine = createStateMachine()

    w3StateMachine.test(props) {
      // Start with W3 activation instructions (expected hardware type is W3)
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_ACTIVATION_INSTRUCTIONS_V2)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap with expected type W3, but device firmware reports W1
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        // The device reports it's actually W1 hardware
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W1))
      }

      // Should silently switch to legacy W1 flow - show legacy fingerprint instructions
      // (not W3 "Finished on your device?" screen)
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_SAVE_FINGERPRINT_INSTRUCTIONS)
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_FINGERPRINT))

      // Second NFC tap should use detected W1 hardware type
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(fingerprintEnrolled)
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_FINGERPRINT_COMPLETE))

      // Flow completes successfully with W1 hardware
      onSuccessCalls.awaitItem().shouldBe(fingerprintEnrolled)
    }
  }

  // W3 Upgrade Hardware Type Enforcement Tests

  test("W3Upgrade context -- first tap detects W1 instead of W3 shows wrong hardware error with retry") {
    val w3StateMachine = createStateMachine()

    val w3UpgradeProps = props.copy(pairingContext = PairingContext.W3Upgrade)

    w3StateMachine.test(w3UpgradeProps) {
      // Start at activation instructions V2
      awaitBody<PairNewHardwareBodyModel> {
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap — device reports W1 instead of W3
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W1))
      }

      // Should show wrong hardware error instead of silently switching
      awaitBody<FormBodyModel> {
        header?.headline.shouldBe("Wrong Bitkey tapped")
        header?.sublineModel?.string.shouldBe("Please tap your new Bitkey device to continue.")
        primaryButton.shouldNotBeNull().text.shouldBe("Retry")
        errorData.shouldNotBeNull().isUserCorrectable.shouldBe(true)
        errorData.shouldNotBeNull().cause.shouldBeInstanceOf<NfcException.WrongHardwareType> {
          it.expected.shouldBe(HardwareType.W3)
          it.actual.shouldBe(HardwareType.W1)
        }
        primaryButton.shouldNotBeNull().onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // Retry goes back to NFC — this time tap the correct W3 device
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W3))
      }

      // Should proceed normally to "Finished on your device?" screen
      awaitBody<CompleteTwoTapBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_COMPLETE_TWO_TAP)
      }
    }
  }

  test("W3Upgrade context -- second tap detects W1 instead of W3 shows wrong hardware error with retry") {
    val w3StateMachine = createStateMachine()

    val w3UpgradeProps = props.copy(pairingContext = PairingContext.W3Upgrade)

    w3StateMachine.test(w3UpgradeProps) {
      // Start at activation instructions V2
      awaitBody<PairNewHardwareBodyModel> {
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap — correct W3 device
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W3))
      }

      // "Finished on your device?" screen
      awaitBody<CompleteTwoTapBodyModel> {
        onContinue()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_FINGERPRINT))

      // Second NFC tap — device reports W1 instead of W3
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(
          FingerprintEnrolled(
            appGlobalAuthKeyHwSignature = AppGlobalAuthKeyHwSignatureMock,
            keyBundle = HwKeyBundleMock,
            sealedCsek = sealedCsekMock,
            sealedSsek = sealedSsekMock,
            serial = "123",
            hardwareType = HardwareType.W1
          )
        )
      }

      // Should show wrong hardware error
      awaitBody<FormBodyModel> {
        header?.headline.shouldBe("Wrong Bitkey tapped")
        primaryButton.shouldNotBeNull().text.shouldBe("Retry")
        errorData.shouldNotBeNull().cause.shouldBeInstanceOf<NfcException.WrongHardwareType> {
          it.expected.shouldBe(HardwareType.W3)
          it.actual.shouldBe(HardwareType.W1)
        }
      }
    }
  }

  test("W3Upgrade context -- first tap detects W3 proceeds normally") {
    val w3StateMachine = createStateMachine()

    val fingerprintEnrolledW3 = fingerprintEnrolled.copy(hardwareType = HardwareType.W3)
    val w3UpgradeProps = props.copy(pairingContext = PairingContext.W3Upgrade)

    w3StateMachine.test(w3UpgradeProps) {
      // Start at activation instructions V2
      awaitBody<PairNewHardwareBodyModel> {
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap — correct W3 device, fingerprint already enrolled
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(fingerprintEnrolledW3)
      }

      // Should complete directly without error
      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_FINGERPRINT_COMPLETE))
      onSuccessCalls.awaitItem().shouldBe(fingerprintEnrolledW3)
    }
  }

  test("Onboarding context -- first tap detects W1 silently switches (not blocked like W3Upgrade)") {
    val w3StateMachine = createStateMachine()

    // Uses Onboarding context, not W3Upgrade — should silently switch, not error
    w3StateMachine.test(props) {
      awaitBody<PairNewHardwareBodyModel> {
        primaryButton.onClick()
      }

      eventTracker.eventCalls.awaitItem().shouldBe(TrackedAction(ACTION_HW_ONBOARDING_OPEN))

      // First NFC tap — W1 device
      awaitBodyMock<NfcSessionUIStateMachineProps<PairingTransactionResponse>>(
        id = nfcSessionUIStateMachine.id
      ) {
        onSuccess(FingerprintEnrollmentStarted(hardwareType = HardwareType.W1))
      }

      // Should silently switch to legacy flow (no error)
      awaitBody<PairNewHardwareBodyModel> {
        eventTrackerScreenInfo.shouldNotBeNull()
          .eventTrackerScreenId
          .shouldBeEqual(PairHardwareEventTrackerScreenId.HW_SAVE_FINGERPRINT_INSTRUCTIONS)
      }
    }
  }
})
