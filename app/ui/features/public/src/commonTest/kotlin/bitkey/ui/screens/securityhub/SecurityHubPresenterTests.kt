package bitkey.ui.screens.securityhub

import bitkey.privilegedactions.FingerprintResetAvailabilityServiceImpl
import bitkey.securitycenter.*
import bitkey.securitycenter.SecurityActionRecommendation.*
import bitkey.ui.framework.test
import bitkey.ui.screens.recovery.KeysetRepairScreen
import bitkey.ui.screens.securityhub.education.SecurityHubEducationScreen
import build.wallet.LoadableValue
import build.wallet.LoadableValue.InitialLoading
import build.wallet.LoadableValue.LoadedValue
import build.wallet.availability.AppFunctionalityServiceFake
import build.wallet.availability.AppFunctionalityStatus.LimitedFunctionality
import build.wallet.availability.BitcoinNetworkUnreachable
import build.wallet.availability.F8eUnreachable
import build.wallet.availability.FunctionalityFeatureStates
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.relationships.TrustedContactAuthenticationState.FAILED
import build.wallet.bitkey.relationships.UnendorsedTrustedContactFake
import build.wallet.cloud.backup.health.EekBackupStatus
import build.wallet.compose.collections.immutableListOf
import build.wallet.database.SecurityInteractionStatus
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue
import build.wallet.feature.flags.FingerprintResetMinFirmwareVersionFeatureFlag
import build.wallet.firmware.EnrolledFingerprints
import build.wallet.firmware.FingerprintHandle
import build.wallet.firmware.FirmwareDeviceInfoMock
import build.wallet.fwup.FirmwareData
import build.wallet.fwup.FirmwareDataPendingUpdateMock
import build.wallet.fwup.FirmwareDataServiceFake
import build.wallet.navigation.v1.NavigationScreenId
import build.wallet.nfc.transaction.ProvisionAppAuthKeyTransactionProviderFake
import build.wallet.platform.haptics.HapticsMock
import build.wallet.router.Router
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.StateMachineMock
import build.wallet.statemachine.cloud.health.CloudBackupHealthDashboardScreen
import build.wallet.statemachine.core.ScreenPresentationStyle
import build.wallet.statemachine.fwup.FwupScreen
import build.wallet.statemachine.moneyhome.card.CardModel
import build.wallet.statemachine.nfc.DescriptorRepairUiProps
import build.wallet.statemachine.nfc.DescriptorRepairUiStateMachine
import build.wallet.statemachine.nfc.NfcSessionUIStateMachine
import build.wallet.statemachine.nfc.NfcSessionUIStateMachineProps
import build.wallet.statemachine.recovery.hardware.HardwareRecoveryStatusCardUiProps
import build.wallet.statemachine.recovery.hardware.HardwareRecoveryStatusCardUiStateMachine
import build.wallet.statemachine.recovery.hardware.fingerprintreset.FingerprintResetStatusCardUiProps
import build.wallet.statemachine.recovery.hardware.fingerprintreset.FingerprintResetStatusCardUiStateMachine
import build.wallet.statemachine.recovery.socrec.RecoveryContactCardsUiProps
import build.wallet.statemachine.recovery.socrec.RecoveryContactCardsUiStateMachine
import build.wallet.statemachine.settings.full.device.fingerprints.ManageFingerprintsOptionsSheet
import build.wallet.statemachine.settings.full.device.fingerprints.ManagingFingerprintsScreen
import build.wallet.statemachine.settings.full.device.fingerprints.fingerprintreset.FingerprintResetProps
import build.wallet.statemachine.settings.full.device.fingerprints.fingerprintreset.FingerprintResetUiStateMachine
import build.wallet.statemachine.status.HomeStatusBannerUiProps
import build.wallet.statemachine.status.HomeStatusBannerUiStateMachine
import build.wallet.statemachine.trustedcontact.view.ViewingRecoveryContactProps
import build.wallet.statemachine.trustedcontact.view.ViewingRecoveryContactUiStateMachine
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.time.ClockFake
import build.wallet.ui.model.status.StatusBannerModel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking

class SecurityHubPresenterTests : FunSpec({
  val clock = ClockFake()
  val securityActionsService = SecurityActionsServiceFake()
  val haptics = HapticsMock()
  val allSetPillSessionManager = object : SecurityHubAllSetPillSessionManager {
    override val hasAutoHiddenPillInCurrentForegroundSession = MutableStateFlow(false)
    override val foregroundSessionGeneration = MutableStateFlow(0)
    override val isAppForegrounded = MutableStateFlow(true)

    override fun markPillAutoHidden(foregroundSessionGeneration: Int): Boolean {
      if (
        this.foregroundSessionGeneration.value == foregroundSessionGeneration &&
        isAppForegrounded.value
      ) {
        hasAutoHiddenPillInCurrentForegroundSession.value = true
        return true
      }

      return false
    }
  }

  val firmwareDataService = FirmwareDataServiceFake()
  firmwareDataService.pendingUpdate = FirmwareDataPendingUpdateMock

  val featureFlagDao = FeatureFlagDaoFake()

  val fingerprintResetMinFirmwareVersionFeatureFlag = FingerprintResetMinFirmwareVersionFeatureFlag(featureFlagDao)

  val fingerprintResetAvailabilityService = FingerprintResetAvailabilityServiceImpl(
    fingerprintResetMinFirmwareVersionFeatureFlag = fingerprintResetMinFirmwareVersionFeatureFlag,
    firmwareDataService = firmwareDataService
  )

  val fingerprintResetUiStateMachine = object : FingerprintResetUiStateMachine,
    ScreenStateMachineMock<FingerprintResetProps>(
      id = "reset-fingerprints"
    ) {}

  val provisionAppAuthKeyTransactionProvider = ProvisionAppAuthKeyTransactionProviderFake()

  val nfcSessionUIStateMachine = object : NfcSessionUIStateMachine,
    ScreenStateMachineMock<NfcSessionUIStateMachineProps<*>>(
      id = "nfc-session"
    ) {}

  val descriptorRepairUiStateMachine = object : DescriptorRepairUiStateMachine,
    ScreenStateMachineMock<DescriptorRepairUiProps>(
      id = "descriptor-repair"
    ) {}

  val recoveryContactCardsUiStateMachine = object : RecoveryContactCardsUiStateMachine,
    StateMachineMock<RecoveryContactCardsUiProps, LoadableValue<ImmutableList<CardModel.Status>>>(
      initialModel = LoadedValue(immutableListOf())
    ) {}

  val hardwareRecoveryStatusCardUiStateMachine = object : HardwareRecoveryStatusCardUiStateMachine,
    StateMachineMock<HardwareRecoveryStatusCardUiProps, LoadableValue<CardModel?>>(
      initialModel = LoadedValue(null)
    ) {}

  val fingerprintResetStatusCardUiStateMachine = object : FingerprintResetStatusCardUiStateMachine,
    StateMachineMock<FingerprintResetStatusCardUiProps, LoadableValue<CardModel?>>(
      initialModel = LoadedValue(null)
    ) {}

  val viewingRecoveryContactUiStateMachine = object : ViewingRecoveryContactUiStateMachine,
    ScreenStateMachineMock<ViewingRecoveryContactProps>(
      id = "viewing-recovery-contact"
    ) {}

  val appFunctionalityService = AppFunctionalityServiceFake()

  val presenter = SecurityHubPresenter(
    securityActionsService = securityActionsService,
    securityHubAllSetPillSessionManager = allSetPillSessionManager,
    homeStatusBannerUiStateMachine = object : HomeStatusBannerUiStateMachine,
      StateMachineMock<HomeStatusBannerUiProps, StatusBannerModel?>(initialModel = null) {},
    firmwareDataService = firmwareDataService,
    recoveryContactCardsUiStateMachine = recoveryContactCardsUiStateMachine,
    viewingRecoveryContactUiStateMachine = viewingRecoveryContactUiStateMachine,
    hardwareRecoveryStatusCardUiStateMachine = hardwareRecoveryStatusCardUiStateMachine,
    fingerprintResetStatusCardUiStateMachine = fingerprintResetStatusCardUiStateMachine,
    fingerprintResetUiStateMachine = fingerprintResetUiStateMachine,
    appFunctionalityService = appFunctionalityService,
    haptics = haptics,
    fingerprintResetAvailabilityService = fingerprintResetAvailabilityService,
    provisionAppAuthKeyTransactionProvider = provisionAppAuthKeyTransactionProvider,
    nfcSessionUIStateMachine = nfcSessionUIStateMachine,
    descriptorRepairUiStateMachine = descriptorRepairUiStateMachine,
  )

  suspend fun setupFingerprintResetMinFirmwareVersion(minFirmwareVersion: String = "1.0.98") {
    fingerprintResetMinFirmwareVersionFeatureFlag.setFlagValue(FeatureFlagValue.StringFlag(minFirmwareVersion))
  }

  fun setupFirmwareVersion(
    version: String,
    hwRevision: String = FirmwareDeviceInfoMock.hwRevision,
  ) {
    firmwareDataService.firmwareData.value = FirmwareData(
      firmwareDeviceInfo = FirmwareDeviceInfoMock.copy(version = version, hwRevision = hwRevision),
      firmwareUpdateState = FirmwareData.FirmwareUpdateState.UpToDate
    )
  }

  fun createFingerprintsAction(
    fingerprintCount: Int = 3,
    fingerprintResetReady: Boolean = true,
    isAppKeyProvisioned: Boolean = true,
  ) = FingerprintsAction(
    fingerprintCount = fingerprintCount,
    firmwareDeviceInfo = FirmwareDeviceInfoMock,
    fingerprintResetReady = fingerprintResetReady,
    isAppKeyProvisioned = isAppKeyProvisioned,
    isFingerprintResetEnabled = true
  )

  fun addFingerprintsActionToService(action: FingerprintsAction) {
    securityActionsService.actions.removeAll { it.type() == SecurityActionType.FINGERPRINTS }
    securityActionsService.actions += action
  }

  fun setSecurityActionsSnapshot(snapshot: SecurityActionsWithRecommendations?) {
    (securityActionsService.securityActionsWithRecommendations as MutableStateFlow).value = snapshot
  }

  fun syncFakeServiceState() {
    setSecurityActionsSnapshot(
      SecurityActionsWithRecommendations(
        securityActions = securityActionsService.actions.filter { it.category() == SecurityActionCategory.SECURITY },
        recoveryActions = securityActionsService.actions.filter { it.category() == SecurityActionCategory.RECOVERY },
        recommendations = securityActionsService.recommendations
      )
    )
  }

  fun createSecurityHubScreen() =
    SecurityHubScreen(
      account = FullAccountMock
    )

  fun createEekBackupHealthAction(
    status: EekBackupStatus = EekBackupStatus.Healthy(lastUploaded = clock.now()),
    featureState: FunctionalityFeatureStates.FeatureState = FunctionalityFeatureStates.FeatureState.Available,
  ) = EekBackupHealthAction(
    cloudBackupStatus = status,
    featureState = featureState
  )

  fun addEekActionToService(action: EekBackupHealthAction) {
    securityActionsService.actions.removeAll { it.type() == SecurityActionType.EEK_BACKUP }
    securityActionsService.actions += action
  }

  beforeTest {
    securityActionsService.clear()
    syncFakeServiceState()
    Router.route = null
    featureFlagDao.reset()
    allSetPillSessionManager.hasAutoHiddenPillInCurrentForegroundSession.value = false
    allSetPillSessionManager.foregroundSessionGeneration.value = 0
    allSetPillSessionManager.isAppForegrounded.value = true
    recoveryContactCardsUiStateMachine.reset()
    hardwareRecoveryStatusCardUiStateMachine.reset()
    fingerprintResetStatusCardUiStateMachine.reset()
    appFunctionalityService.reset()
  }

  test("clicking firmware update navigates to the correct route") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(UPDATE_FIRMWARE)
      }
      it.goToCalls.awaitItem().shouldBeTypeOf<FwupScreen>()
    }
  }

  test("all-set starts visible and auto-hides later in the session") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeTrue()
        autoHideAllSetPillAfterDelay.shouldBeTrue()
        hideAllSetPillOnEntry.shouldBeFalse()
      }
    }
  }

  test("a Bitcoin-network-only outage keeps Security Hub online") {
    appFunctionalityService.status.value = LimitedFunctionality(
      cause = BitcoinNetworkUnreachable(usingCustomServer = true, lastSyncTime = null)
    )

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        isOffline.shouldBeFalse()
        showAllSetState.shouldBeTrue()
      }
    }
  }

  test("an F8e outage still shows Security Hub as offline") {
    appFunctionalityService.status.value = LimitedFunctionality(
      cause = F8eUnreachable(lastReachableTime = null),
      additionalCauses = listOf(BitcoinNetworkUnreachable(usingCustomServer = false, lastSyncTime = null))
    )

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        isOffline.shouldBeTrue()
        showAllSetState.shouldBeFalse()
      }
    }
  }

  test("all-set starts hidden after the pill already auto-hid this session") {
    allSetPillSessionManager.markPillAutoHidden(allSetPillSessionManager.foregroundSessionGeneration.value)

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeTrue()
        autoHideAllSetPillAfterDelay.shouldBeFalse()
        hideAllSetPillOnEntry.shouldBeTrue()
      }
    }
  }

  test("all-set waits for security actions to initialize before showing or managing the pill") {
    setSecurityActionsSnapshot(null)

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeFalse()
        autoHideAllSetPillAfterDelay.shouldBeFalse()
        hideAllSetPillOnEntry.shouldBeFalse()
      }

      syncFakeServiceState()

      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeTrue()
        autoHideAllSetPillAfterDelay.shouldBeTrue()
        hideAllSetPillOnEntry.shouldBeFalse()
      }
    }
  }

  test("all-set waits for recovery contact cards to initialize before showing or managing the pill") {
    recoveryContactCardsUiStateMachine.emitModel(
      InitialLoading
    )

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeFalse()
        autoHideAllSetPillAfterDelay.shouldBeFalse()
        hideAllSetPillOnEntry.shouldBeFalse()
      }

      recoveryContactCardsUiStateMachine.emitModel(
        LoadedValue(immutableListOf())
      )

      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeTrue()
        autoHideAllSetPillAfterDelay.shouldBeTrue()
        hideAllSetPillOnEntry.shouldBeFalse()
      }
    }
  }

  test("all-set waits for fingerprint reset card to initialize before showing or managing the pill") {
    fingerprintResetStatusCardUiStateMachine.emitModel(
      InitialLoading
    )

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeFalse()
        autoHideAllSetPillAfterDelay.shouldBeFalse()
        hideAllSetPillOnEntry.shouldBeFalse()
      }

      fingerprintResetStatusCardUiStateMachine.emitModel(
        LoadedValue(null)
      )

      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeTrue()
        autoHideAllSetPillAfterDelay.shouldBeTrue()
        hideAllSetPillOnEntry.shouldBeFalse()
      }
    }
  }

  test("all-set waits for hardware recovery card to initialize before showing or managing the pill") {
    hardwareRecoveryStatusCardUiStateMachine.emitModel(
      InitialLoading
    )

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeFalse()
        autoHideAllSetPillAfterDelay.shouldBeFalse()
        hideAllSetPillOnEntry.shouldBeFalse()
      }

      hardwareRecoveryStatusCardUiStateMachine.emitModel(
        LoadedValue(null)
      )

      awaitBody<SecurityHubBodyModel> {
        showAllSetState.shouldBeTrue()
        autoHideAllSetPillAfterDelay.shouldBeTrue()
        hideAllSetPillOnEntry.shouldBeFalse()
      }
    }
  }

  test("all-set restarts the auto-hide delay after the app returns to foreground") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        autoHideAllSetPillAfterDelay.shouldBeTrue()
        hideAllSetPillOnEntry.shouldBeFalse()
      }

      allSetPillSessionManager.isAppForegrounded.value = false
      allSetPillSessionManager.foregroundSessionGeneration.value += 1

      awaitUntilBody<SecurityHubBodyModel>(
        matching = { body -> !body.autoHideAllSetPillAfterDelay }
      ) {
        autoHideAllSetPillAfterDelay.shouldBeFalse()
        hideAllSetPillOnEntry.shouldBeFalse()
      }

      allSetPillSessionManager.isAppForegrounded.value = true

      awaitUntilBody<SecurityHubBodyModel>(
        matching = { body -> body.autoHideAllSetPillAfterDelay }
      ) {
        autoHideAllSetPillAfterDelay.shouldBeTrue()
        hideAllSetPillOnEntry.shouldBeFalse()
      }
    }
  }

  test("clicking provision app key navigates to its own education screen") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(PROVISION_APP_KEY_TO_HARDWARE)
      }
      it.goToCalls.awaitItem()
        .shouldBeTypeOf<SecurityHubEducationScreen.ProvisionAppKeyEducation>()
    }
  }

  test("exiting app key provisioning routes to a viewing-state security hub") {
    // The provisioning screen carries initialState = ProvisioningAppKeyState. Destinations
    // opened from it capture it as their origin, so exiting must replace the route rather
    // than only resetting local state, or returning would re-launch the NFC flow.
    listOf<suspend (NfcSessionUIStateMachineProps<Unit>) -> Unit>(
      { props -> props.onSuccess(Unit) },
      { props -> props.onCancel() }
    ).forEach { exit ->
      val screen = SecurityHubScreen(
        account = FullAccountMock,
        initialState = SecurityHubUiState.ProvisioningAppKeyState
      )

      presenter.test(screen) {
        lateinit var nfcProps: NfcSessionUIStateMachineProps<Unit>
        awaitBodyMock<NfcSessionUIStateMachineProps<*>>(id = "nfc-session") {
          @Suppress("UNCHECKED_CAST")
          nfcProps = this as NfcSessionUIStateMachineProps<Unit>
        }

        exit(nfcProps)

        // Exiting also resets local state, so the hub body is emitted too.
        awaitBody<SecurityHubBodyModel>()

        it.goToCalls.awaitItem()
          .shouldBeTypeOf<SecurityHubScreen>()
          .initialState.shouldBe(SecurityHubUiState.ViewingSecurityHub)
      }
    }
  }

  test("canceling fingerprint reset routes to a viewing-state security hub") {
    val screen = SecurityHubScreen(
      account = FullAccountMock,
      initialState = SecurityHubUiState.FingerprintResetState
    )

    presenter.test(screen) {
      awaitBodyMock<FingerprintResetProps>(id = "reset-fingerprints") {
        onCancel()
      }

      // Canceling also resets local state, so the hub body is emitted too.
      awaitBody<SecurityHubBodyModel>()

      it.goToCalls.awaitItem()
        .shouldBeTypeOf<SecurityHubScreen>()
        .initialState.shouldBe(SecurityHubUiState.ViewingSecurityHub)
    }
  }

  test("destinations opened from security hub return to a viewing-state hub") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(UPDATE_FIRMWARE)
      }

      it.goToCalls.awaitItem()
        .shouldBeTypeOf<FwupScreen>()
        .onExit?.invoke()

      it.goToCalls.awaitItem()
        .shouldBeTypeOf<SecurityHubScreen>()
        .initialState.shouldBe(SecurityHubUiState.ViewingSecurityHub)
    }
  }

  test("clicking EEK navigates to the education when not backed up") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(BACKUP_EAK)
      }
      it.goToCalls.awaitItem().shouldBeTypeOf<SecurityHubEducationScreen.RecommendationEducation>()
    }
  }

  test("clicking EEK navigates to the setting when backed up") {
    val action = createEekBackupHealthAction()
    addEekActionToService(action)

    presenter.test(createSecurityHubScreen()) {
      awaitUntilBody<SecurityHubBodyModel> {
        onSecurityActionClick(action)
      }
      it.goToCalls.awaitItem().shouldBeTypeOf<CloudBackupHealthDashboardScreen>()
    }
  }

  test("clicking a fingerprint navigates to the education screen") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(ADD_FINGERPRINTS)
      }
      it.goToCalls.awaitItem().shouldBeTypeOf<SecurityHubEducationScreen.RecommendationEducation>()
    }
  }

  test("tapping fingerprint action triggers manage fingerprints sheet") {
    val action = createFingerprintsAction()
    addFingerprintsActionToService(action)

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onSecurityActionClick(action)
      }

      it.showSheetCalls.awaitItem().shouldBeTypeOf<ManageFingerprintsOptionsSheet>()
    }
  }

  // TODO: fix flaky test
  xtest("fingerprint reset disabled when firmware version too old") {
    setupFingerprintResetMinFirmwareVersion()
    setupFirmwareVersion("1.0.97")

    val action = createFingerprintsAction(
      fingerprintResetReady = false
    )
    addFingerprintsActionToService(action)

    presenter.test(createSecurityHubScreen()) {
      awaitUntilBody<SecurityHubBodyModel> {
        onSecurityActionClick(action)
      }

      it.showSheetCalls.awaitItem().run {
        shouldBeTypeOf<ManageFingerprintsOptionsSheet>()
        fingerprintResetEnabled.shouldBeFalse()
      }
    }
  }

  // TODO: fix flaky test
  xtest("fingerprint reset enabled when firmware version meets requirement") {
    setupFingerprintResetMinFirmwareVersion()
    setupFirmwareVersion("1.0.98")

    val action = createFingerprintsAction(
      fingerprintResetReady = false
    )
    addFingerprintsActionToService(action)

    presenter.test(createSecurityHubScreen()) {
      awaitUntilBody<SecurityHubBodyModel> {
        onSecurityActionClick(action)
      }

      it.showSheetCalls.awaitItem().run {
        shouldBeTypeOf<ManageFingerprintsOptionsSheet>()
        fingerprintResetEnabled.shouldBeTrue()
      }
    }
  }

  test("fingerprintResetReady false should not show COMPLETE_FINGERPRINT_RESET recommendation") {
    setupFingerprintResetMinFirmwareVersion()

    val action = createFingerprintsAction(
      fingerprintCount = 1,
      fingerprintResetReady = false
    )
    addFingerprintsActionToService(action)

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        recommendations.none { it == COMPLETE_FINGERPRINT_RESET }.shouldBeTrue()
      }
    }
  }

  test("both ADD_FINGERPRINTS and COMPLETE_FINGERPRINT_RESET recommendations present") {
    setupFingerprintResetMinFirmwareVersion()

    val action = createFingerprintsAction(fingerprintCount = 1)
    addFingerprintsActionToService(action)

    securityActionsService.recommendations.clear()
    securityActionsService.recommendations.addAll(action.getRecommendations())

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        recommendations.contains(ADD_FINGERPRINTS).shouldBeTrue()
        recommendations.contains(COMPLETE_FINGERPRINT_RESET).shouldBeTrue()
      }
    }
  }

  test("clicking complete fingerprint reset transitions to fingerprint reset state") {
    setupFingerprintResetMinFirmwareVersion()

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(COMPLETE_FINGERPRINT_RESET)
      }

      awaitBodyMock<FingerprintResetProps>(
        id = fingerprintResetUiStateMachine.id
      ) {
        account.shouldBe(FullAccountMock)
        onCancel()
      }

      // Entered by local state change, so the route already equals the viewing-state hub
      // and the real Navigator.goTo() would no-op. Cancel must still return to the hub
      // body via local state.
      awaitBody<SecurityHubBodyModel>()

      it.goToCalls.awaitItem()
        .shouldBeTypeOf<SecurityHubScreen>()
        .initialState.shouldBe(SecurityHubUiState.ViewingSecurityHub)
    }
  }

  test("fingerprint reset onComplete callback navigates to manage fingerprints") {
    setupFingerprintResetMinFirmwareVersion()

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(COMPLETE_FINGERPRINT_RESET)
      }

      awaitBodyMock<FingerprintResetProps>(
        id = fingerprintResetUiStateMachine.id
      ) {
        account.shouldBe(FullAccountMock)
        onComplete(
          EnrolledFingerprints(
            fingerprintHandles = listOf(
              FingerprintHandle(index = 0, label = "Fingerprint 1")
            )
          )
        )
      }

      it.goToCalls.awaitItem().shouldBeTypeOf<ManagingFingerprintsScreen>()
    }
  }

  test("fingerprint reset onFwUpRequired callback navigates to firmware update") {
    setupFingerprintResetMinFirmwareVersion()

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(COMPLETE_FINGERPRINT_RESET)
      }

      awaitBodyMock<FingerprintResetProps>(
        id = fingerprintResetUiStateMachine.id
      ) {
        account.shouldBe(FullAccountMock)
        onFwUpRequired()
      }

      it.goToCalls.awaitItem().shouldBeTypeOf<FwupScreen>()
    }
  }

  test("recommendation maps to the correct navigation id") {
    entries.forEach { recommendation ->
      when (recommendation) {
        BACKUP_MOBILE_KEY -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MOBILE_KEY_BACKUP)
        BACKUP_EAK -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_EAK_BACKUP_HEALTH)
        ADD_FINGERPRINTS -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_FINGERPRINTS)
        COMPLETE_FINGERPRINT_RESET -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_FINGERPRINTS)
        PROVISION_APP_KEY_TO_HARDWARE -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_FINGERPRINTS)
        ADD_TRUSTED_CONTACTS -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_RECOVERY_CONTACTS)
        ENABLE_CRITICAL_ALERTS, ENABLE_PUSH_NOTIFICATIONS, ENABLE_SMS_NOTIFICATIONS,
        ENABLE_EMAIL_NOTIFICATIONS,
        -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_CRITICAL_ALERTS)
        ADD_BENEFICIARY -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_INHERITANCE)
        SETUP_BIOMETRICS -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_BIOMETRIC)
        PAIR_HARDWARE_DEVICE -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_PAIR_DEVICE)
        PROVISION_HARDWARE_DESCRIPTOR -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_BITKEY_DEVICE)
        UPDATE_FIRMWARE -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_UPDATE_FIRMWARE)
        ENABLE_TRANSACTION_VERIFICATION -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_TX_VERIFICATION_POLICY)
        REPAIR_KEYSET_MISMATCH -> recommendation.navigationScreenId()
          .shouldBe(NavigationScreenId.NAVIGATION_SCREEN_ID_KEYSET_REPAIR)
      }
    }
  }

  test("tapping PROVISION_HARDWARE_DESCRIPTOR recommendation opens descriptor repair") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(PROVISION_HARDWARE_DESCRIPTOR)
      }
      awaitBodyMock<DescriptorRepairUiProps>(id = descriptorRepairUiStateMachine.id) {
        fullAccount.shouldBe(FullAccountMock)
        presentationStyle.shouldBe(ScreenPresentationStyle.Modal)
      }
    }
  }

  test("tapping REPAIR_KEYSET_MISMATCH recommendation navigates to keyset repair screen") {
    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel> {
        onRecommendationClick(REPAIR_KEYSET_MISMATCH)
      }
      it.goToCalls.awaitItem().shouldBeTypeOf<KeysetRepairScreen>()
    }
  }

  test("failed recovery contact card opens recovery contact detail flow") {
    val failedContact = UnendorsedTrustedContactFake.copy(authenticationState = FAILED)

    presenter.test(createSecurityHubScreen()) {
      awaitBody<SecurityHubBodyModel>()

      recoveryContactCardsUiStateMachine.props.onClick(failedContact)

      awaitBodyMock<ViewingRecoveryContactProps>(
        id = viewingRecoveryContactUiStateMachine.id
      ) {
        recoveryContact.shouldBe(failedContact)
        account.shouldBe(FullAccountMock)
      }
    }
  }

  test("markAllRecommendationsViewed marks all NEW recommendations as VIEWED with timestamps") {
    securityActionsService.statuses = entries.mapIndexed { i, rec ->
      SecurityRecommendationWithStatus(
        recommendation = rec,
        interactionStatus = if (i % 2 == 0) SecurityInteractionStatus.NEW else SecurityInteractionStatus.VIEWED,
        lastRecommendationTriggeredAt = clock.now(),
        lastInteractedAt = if (i % 2 == 0) null else clock.now(),
        recordUpdatedAt = clock.now()
      )
    }
    runBlocking {
      securityActionsService.markAllRecommendationsViewed()
      securityActionsService.statuses.forEach { status ->
        status.interactionStatus shouldBe SecurityInteractionStatus.VIEWED
        (status.lastInteractedAt?.toEpochMilliseconds() ?: -1) shouldBe status.recordUpdatedAt.toEpochMilliseconds()
        status.lastInteractedAt shouldNotBe null
      }
    }
  }
})
