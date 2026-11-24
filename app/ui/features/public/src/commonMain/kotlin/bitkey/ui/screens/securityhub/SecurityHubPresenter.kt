package bitkey.ui.screens.securityhub

import androidx.compose.runtime.*
import bitkey.account.HardwareType
import bitkey.privilegedactions.FingerprintResetAvailabilityService
import bitkey.securitycenter.SecurityAction
import bitkey.securitycenter.SecurityActionRecommendation
import bitkey.securitycenter.SecurityActionRecommendation.*
import bitkey.securitycenter.SecurityActionType.*
import bitkey.securitycenter.SecurityActionsService
import bitkey.securitycenter.SecurityActionsWithRecommendations
import bitkey.ui.framework.Navigator
import bitkey.ui.framework.Screen
import bitkey.ui.framework.ScreenPresenter
import bitkey.ui.screens.device.DeviceSettingsScreen
import bitkey.ui.screens.recovery.KeysetRepairScreen
import bitkey.ui.screens.recoverychannels.RecoveryChannelSettingsScreen
import bitkey.ui.screens.securityhub.SecurityHubUiState.ViewingRecoveryContactDetails
import bitkey.ui.screens.securityhub.education.SecurityHubEducationScreen
import bitkey.ui.sheets.ViewInvitationSheet
import build.wallet.LoadableValue
import build.wallet.LoadableValue.InitialLoading
import build.wallet.LoadableValue.LoadedValue
import build.wallet.analytics.events.screen.context.NfcEventTrackerScreenIdContext
import build.wallet.availability.AppFunctionalityService
import build.wallet.availability.AppFunctionalityStatus
import build.wallet.availability.BitcoinNetworkUnreachable
import build.wallet.bitkey.account.FullAccount
import build.wallet.bitkey.relationships.EndorsedTrustedContact
import build.wallet.bitkey.relationships.Invitation
import build.wallet.bitkey.relationships.UnendorsedTrustedContact
import build.wallet.compose.collections.buildImmutableList
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.firmware.EnrolledFingerprints
import build.wallet.fwup.FirmwareData
import build.wallet.fwup.FirmwareDataService
import build.wallet.isLoaded
import build.wallet.navigation.v1.NavigationScreenId
import build.wallet.nfc.transaction.ProvisionAppAuthKeyTransactionProvider
import build.wallet.platform.haptics.Haptics
import build.wallet.platform.haptics.HapticsEffect
import build.wallet.router.Route
import build.wallet.router.Router
import build.wallet.statemachine.biometric.BiometricSettingScreen
import build.wallet.statemachine.cloud.health.CloudBackupHealthDashboardScreen
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.ScreenPresentationStyle
import build.wallet.statemachine.fwup.FwupScreen
import build.wallet.statemachine.moneyhome.card.CardListModel
import build.wallet.statemachine.nfc.DescriptorRepairUiProps
import build.wallet.statemachine.nfc.DescriptorRepairUiStateMachine
import build.wallet.statemachine.nfc.NfcSessionUIStateMachine
import build.wallet.statemachine.nfc.NfcSessionUIStateMachineProps
import build.wallet.statemachine.nfc.NfcSessionUIStateMachineProps.HardwareVerification
import build.wallet.statemachine.settings.SettingsAppSegment
import build.wallet.statemachine.recovery.hardware.HardwareRecoveryStatusCardUiProps
import build.wallet.statemachine.recovery.hardware.HardwareRecoveryStatusCardUiStateMachine
import build.wallet.statemachine.recovery.hardware.fingerprintreset.FingerprintResetStatusCardUiProps
import build.wallet.statemachine.recovery.hardware.fingerprintreset.FingerprintResetStatusCardUiStateMachine
import build.wallet.statemachine.recovery.socrec.RecoveryContactCardsUiProps
import build.wallet.statemachine.recovery.socrec.RecoveryContactCardsUiStateMachine
import build.wallet.statemachine.recovery.socrec.TrustedContactManagementScreen
import build.wallet.statemachine.settings.full.device.fingerprints.EntryPoint
import build.wallet.statemachine.settings.full.device.fingerprints.ManageFingerprintsOptionsSheet
import build.wallet.statemachine.settings.full.device.fingerprints.ManagingFingerprintsScreen
import build.wallet.statemachine.settings.full.device.fingerprints.fingerprintreset.FingerprintResetProps
import build.wallet.statemachine.settings.full.device.fingerprints.fingerprintreset.FingerprintResetUiStateMachine
import build.wallet.statemachine.settings.full.notifications.Source
import build.wallet.statemachine.status.AppFunctionalityStatusScreen
import build.wallet.statemachine.status.BannerContext
import build.wallet.statemachine.status.BannerType.OfflineStatus
import build.wallet.statemachine.status.HomeStatusBannerUiProps
import build.wallet.statemachine.status.HomeStatusBannerUiStateMachine
import build.wallet.statemachine.trustedcontact.view.ViewingRecoveryContactProps
import build.wallet.statemachine.trustedcontact.view.ViewingRecoveryContactUiStateMachine
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch

// TODO remove dependency on full account when children no longer need it
data class SecurityHubScreen(
  val account: FullAccount,
  val initialState: SecurityHubUiState = SecurityHubUiState.ViewingSecurityHub,
) : Screen

@BitkeyInject(ActivityScope::class)
class SecurityHubPresenter(
  private val securityActionsService: SecurityActionsService,
  private val securityHubAllSetPillSessionManager: SecurityHubAllSetPillSessionManager,
  private val homeStatusBannerUiStateMachine: HomeStatusBannerUiStateMachine,
  private val firmwareDataService: FirmwareDataService,
  private val recoveryContactCardsUiStateMachine: RecoveryContactCardsUiStateMachine,
  private val viewingRecoveryContactUiStateMachine: ViewingRecoveryContactUiStateMachine,
  private val hardwareRecoveryStatusCardUiStateMachine: HardwareRecoveryStatusCardUiStateMachine,
  private val fingerprintResetStatusCardUiStateMachine: FingerprintResetStatusCardUiStateMachine,
  private val fingerprintResetUiStateMachine: FingerprintResetUiStateMachine,
  private val appFunctionalityService: AppFunctionalityService,
  private val haptics: Haptics,
  private val fingerprintResetAvailabilityService: FingerprintResetAvailabilityService,
  private val provisionAppAuthKeyTransactionProvider: ProvisionAppAuthKeyTransactionProvider,
  private val nfcSessionUIStateMachine: NfcSessionUIStateMachine,
  private val descriptorRepairUiStateMachine: DescriptorRepairUiStateMachine,
) : ScreenPresenter<SecurityHubScreen> {
  @Suppress("CyclomaticComplexMethod")
  @Composable
  override fun model(
    navigator: Navigator,
    screen: SecurityHubScreen,
  ): ScreenModel {
    val scope = rememberStableCoroutineScope()

    var uiState: SecurityHubUiState by remember {
      mutableStateOf(screen.initialState)
    }

    /**
     * The Security Hub route to hand to other screens, and to return to when a nested flow
     * exits.
     *
     * [screen] may carry a non-default [SecurityHubScreen.initialState] (for example
     * [SecurityHubUiState.ProvisioningAppKeyState]). Destinations capture their origin and
     * navigate back to it, and a re-composed presenter starts from `initialState`, so
     * handing out [screen] directly would re-launch that nested flow on return.
     */
    val viewingScreen = remember(screen.account) {
      SecurityHubScreen(account = screen.account)
    }

    /**
     * Leave a nested flow (fingerprint reset, app key provisioning) back to the hub.
     *
     * Resets local state *and* normalizes the route. Both are needed: the flow can be
     * entered either by local state change (route already equals [viewingScreen], and
     * `Navigator.goTo` no-ops on an equal screen) or by navigating to a [SecurityHubScreen]
     * carrying that state as its `initialState`.
     */
    val exitToViewingSecurityHub = {
      uiState = SecurityHubUiState.ViewingSecurityHub
      navigator.goTo(viewingScreen)
    }

    val onCannotUnlockFingerprints = {
      uiState = SecurityHubUiState.FingerprintResetState
    }

    val securityActionsWithRecommendationsOrNull = remember {
      securityActionsService.securityActionsWithRecommendations
    }.collectAsState().value
    val securityActionsWithRecommendations =
      securityActionsWithRecommendationsOrNull ?: EmptySecurityActionsWithRecommendations

    val isFingerprintResetEnabled by remember {
      fingerprintResetAvailabilityService.isAvailable()
    }.collectAsState(initial = false)

    val firmwareUpdateData by remember {
      firmwareDataService.firmwareData()
    }.collectAsState()

    val canEditFingerprints = when (val info = firmwareUpdateData.firmwareDeviceInfo) {
      null -> true
      else -> info.hardwareType() != HardwareType.W3
    }

    val homeStatusBannerModel = homeStatusBannerUiStateMachine.model(
      props = HomeStatusBannerUiProps(
        bannerContext = BannerContext.SecurityHub,
        onBannerClick = {
          when (it) {
            OfflineStatus -> navigator.goTo(
              AppFunctionalityStatusScreen(
                originScreen = viewingScreen
              )
            )
            else -> {} // no-op since we are in Security Hub
          }
        }
      )
    )

    val fingerprintResetStatusCardModel = fingerprintResetStatusCardUiStateMachine.model(
      props = FingerprintResetStatusCardUiProps(
        account = screen.account,
        onClick = { _ ->
          uiState = SecurityHubUiState.FingerprintResetState
        }
      )
    )

    val functionalityStatus by remember {
      appFunctionalityService.status
    }.collectAsState()
    val hasAutoHiddenAllSetPill by remember {
      securityHubAllSetPillSessionManager.hasAutoHiddenPillInCurrentForegroundSession
    }.collectAsState()
    val allSetPillForegroundSessionGeneration by remember {
      securityHubAllSetPillSessionManager.foregroundSessionGeneration
    }.collectAsState()
    val isAppForegrounded by remember {
      securityHubAllSetPillSessionManager.isAppForegrounded
    }.collectAsState()

    val hardwareRecoveryStatusCardModel = hardwareRecoveryStatusCardUiStateMachine.model(
      HardwareRecoveryStatusCardUiProps(
        account = screen.account,
        onClick = {
          Router.route = Route.NavigationDeeplink(
            screen = NavigationScreenId.NAVIGATION_SCREEN_ID_PAIR_DEVICE
          )
        }
      )
    )

    val recoveryContactCardsModel = recoveryContactCardsModel(
      recoveryContactCardsUiStateMachine,
      navigator,
      viewingScreen,
      setState = { uiState = it }
    )

    val cardsModel = CardListModel(
      cards = buildImmutableList {
        hardwareRecoveryStatusCardModel.loadedValueOrNull()?.let { add(it) }
        fingerprintResetStatusCardModel.loadedValueOrNull()?.let { add(it) }
        recoveryContactCardsModel.loadedValueOrNull()?.forEach(::add)
      }.toImmutableList()
    )

    // Mark all recommendations as viewed when Security Hub is entered
    LaunchedEffect("mark-all-recommendations-viewed") {
      securityActionsService.markAllRecommendationsViewed()
    }

    val shouldShowAllSetState = securityActionsWithRecommendationsOrNull.shouldShowAllSetState(
      functionalityStatus = functionalityStatus,
      isHardwareRecoveryStatusCardLoaded = hardwareRecoveryStatusCardModel.isLoaded(),
      isFingerprintResetStatusCardLoaded = fingerprintResetStatusCardModel.isLoaded(),
      areRecoveryContactCardsLoaded = recoveryContactCardsModel.isLoaded(),
      cardsModel = cardsModel
    )

    val securityHubBodyModel = SecurityHubBodyModel(
      isOffline = functionalityStatus.isOffline,
      atRiskRecommendations = securityActionsWithRecommendations.atRiskRecommendations.toImmutableList(),
      recommendations = securityActionsWithRecommendations.recommendations.toImmutableList(),
      cardsModel = cardsModel,
      showAllSetState = shouldShowAllSetState,
      foregroundSessionGeneration = allSetPillForegroundSessionGeneration,
      securityActions = securityActionsWithRecommendations.securityActions,
      recoveryActions = securityActionsWithRecommendations.recoveryActions,
      autoHideAllSetPillAfterDelay =
        shouldShowAllSetState && isAppForegrounded && !hasAutoHiddenAllSetPill,
      hideAllSetPillOnEntry =
        shouldShowAllSetState && isAppForegrounded && hasAutoHiddenAllSetPill,
      onAllSetPillAutoHidden = {
        securityHubAllSetPillSessionManager.markPillAutoHidden(allSetPillForegroundSessionGeneration)
      },
      onRecommendationClick = { recommendation ->
        when (recommendation) {
          COMPLETE_FINGERPRINT_RESET -> {
            uiState = SecurityHubUiState.FingerprintResetState
          }
          PROVISION_HARDWARE_DESCRIPTOR -> {
            uiState = SecurityHubUiState.DescriptorRepairState
          }
          PROVISION_APP_KEY_TO_HARDWARE -> {
            navigator.goTo(
              screen = SecurityHubEducationScreen.ProvisionAppKeyEducation(
                originScreen = viewingScreen,
                firmwareData = firmwareUpdateData.firmwareUpdateState
              )
            )
          }
          else -> {
            if (recommendation.hasEducation) {
              navigator.goTo(
                screen = SecurityHubEducationScreen.RecommendationEducation(
                  recommendation = recommendation,
                  originScreen = viewingScreen,
                  firmwareData = firmwareUpdateData.firmwareUpdateState
                )
              )
            } else {
              navigator.navigateToScreen(
                id = recommendation.navigationScreenId(),
                originScreen = viewingScreen,
                firmwareUpdateData = firmwareUpdateData.firmwareUpdateState,
                isFingerprintResetEnabled = isFingerprintResetEnabled,
                canEditFingerprints = canEditFingerprints,
                onCannotUnlockFingerprints = onCannotUnlockFingerprints
              )
            }
          }
        }
      },
      onSecurityActionClick = { securityAction ->
        navigator.navigateToScreen(
          id = securityAction.navigationScreenId(),
          originScreen = viewingScreen,
          firmwareUpdateData = firmwareUpdateData.firmwareUpdateState,
          isFingerprintResetEnabled = isFingerprintResetEnabled,
          canEditFingerprints = canEditFingerprints,
          onCannotUnlockFingerprints = onCannotUnlockFingerprints
        )
      },
      onHomeTabClick = {
        scope.launch {
          haptics.vibrate(effect = HapticsEffect.LightClick)
          navigator.exit()
        }
      },
      trailingToolbarAccessoryModel = securityHubToolbarAccessoryModel(
        onClick = {
          navigator.navigateToScreen(
            id = NavigationScreenId.NAVIGATION_SCREEN_ID_SETTINGS,
            originScreen = viewingScreen,
            firmwareUpdateData = firmwareUpdateData.firmwareUpdateState,
            isFingerprintResetEnabled = isFingerprintResetEnabled,
            canEditFingerprints = canEditFingerprints,
            onCannotUnlockFingerprints = onCannotUnlockFingerprints
          )
        }
      ),
      haptics = haptics
    )

    return when (val currentState = uiState) {
      is SecurityHubUiState.ViewingSecurityHub -> {
        ScreenModel(
          body = securityHubBodyModel,
          presentationStyle = ScreenPresentationStyle.RootFullScreen,
          statusBannerModel = homeStatusBannerModel
        )
      }

      is ViewingRecoveryContactDetails -> {
        val contactScreenModel = viewingRecoveryContactUiStateMachine.model(
          ViewingRecoveryContactProps(
            screenBody = securityHubBodyModel,
            recoveryContact = currentState.contact,
            account = screen.account,
            afterContactRemoved = {
              uiState = SecurityHubUiState.ViewingSecurityHub
            },
            onExit = {
              uiState = SecurityHubUiState.ViewingSecurityHub
            }
          )
        )
        if (contactScreenModel.body === securityHubBodyModel) {
          contactScreenModel.copy(
            presentationStyle = ScreenPresentationStyle.RootFullScreen,
            statusBannerModel = homeStatusBannerModel
          )
        } else {
          contactScreenModel
        }
      }

      is SecurityHubUiState.FingerprintResetState -> {
        fingerprintResetUiStateMachine.model(
          props = FingerprintResetProps(
            onComplete = { enrolledFingerprints ->
              onEditFingerprints(
                navigator,
                viewingScreen,
                firmwareUpdateData.firmwareUpdateState,
                enrolledFingerprints
              )
            },
            onCancel = exitToViewingSecurityHub,
            onFwUpRequired = {
              navigator.navigateToScreen(
                id = NavigationScreenId.NAVIGATION_SCREEN_ID_UPDATE_FIRMWARE,
                originScreen = viewingScreen,
                firmwareUpdateData = firmwareUpdateData.firmwareUpdateState,
                isFingerprintResetEnabled = isFingerprintResetEnabled,
                canEditFingerprints = canEditFingerprints
              )
            },
            account = screen.account
          )
        )
      }
      is SecurityHubUiState.DescriptorRepairState -> {
        descriptorRepairUiStateMachine.model(
          props = DescriptorRepairUiProps(
            fullAccount = screen.account,
            presentationStyle = ScreenPresentationStyle.Modal,
            onRepairComplete = exitToViewingSecurityHub,
            onBack = exitToViewingSecurityHub
          )
        )
      }
      is SecurityHubUiState.ProvisioningAppKeyState -> {
        nfcSessionUIStateMachine.model(
          props = NfcSessionUIStateMachineProps(
            transaction = provisionAppAuthKeyTransactionProvider(
              appGlobalAuthPublicKey = screen.account.keybox.activeAppKeyBundle.authKey,
              onSuccess = exitToViewingSecurityHub,
              onCancel = exitToViewingSecurityHub
            ),
            screenPresentationStyle = ScreenPresentationStyle.Modal,
            segment = SettingsAppSegment.Device,
            actionDescription = "Provisioning app auth key to hardware from Security Hub",
            eventTrackerContext = NfcEventTrackerScreenIdContext.APP_DELAY_NOTIFY_PROVISION_APP_AUTH_KEY,
            hardwareVerification = HardwareVerification.Required()
          )
        )
      }
    }
  }
}

@Composable
private fun recoveryContactCardsModel(
  recoveryContactCardsUiStateMachine: RecoveryContactCardsUiStateMachine,
  navigator: Navigator,
  /** Must be a viewing-state Security Hub route, so returning here doesn't re-enter a flow. */
  screen: SecurityHubScreen,
  setState: (SecurityHubUiState) -> Unit,
) = recoveryContactCardsUiStateMachine.model(
  RecoveryContactCardsUiProps(
    onClick = {
      when (it) {
        is EndorsedTrustedContact -> {
          navigator.goTo(
            TrustedContactManagementScreen(
              account = screen.account,
              onExit = { navigator.goTo(screen) }
            )
          )
        }
        is Invitation -> navigator.showSheet(
          ViewInvitationSheet(
            account = screen.account,
            invitation = it,
            origin = screen
          )
        )
        is UnendorsedTrustedContact -> setState(ViewingRecoveryContactDetails(it))
      }
    }
  )
)

private fun <T> LoadableValue<T>.loadedValueOrNull(): T? =
  when (this) {
    InitialLoading -> null
    is LoadedValue -> value
  }

// Security actions don't need the Bitcoin network, so a Bitcoin-only outage doesn't count.
private val AppFunctionalityStatus.isOffline: Boolean
  get() = this is AppFunctionalityStatus.LimitedFunctionality && cause !is BitcoinNetworkUnreachable

private fun SecurityActionsWithRecommendations?.shouldShowAllSetState(
  functionalityStatus: AppFunctionalityStatus,
  isHardwareRecoveryStatusCardLoaded: Boolean,
  isFingerprintResetStatusCardLoaded: Boolean,
  areRecoveryContactCardsLoaded: Boolean,
  cardsModel: CardListModel,
): Boolean {
  return this != null &&
    !functionalityStatus.isOffline &&
    isHardwareRecoveryStatusCardLoaded &&
    isFingerprintResetStatusCardLoaded &&
    areRecoveryContactCardsLoaded &&
    atRiskRecommendations.isEmpty() &&
    recommendations.isEmpty() &&
    cardsModel.cards.isEmpty()
}

fun Navigator.navigateToScreen(
  id: NavigationScreenId,
  originScreen: SecurityHubScreen,
  firmwareUpdateData: FirmwareData.FirmwareUpdateState,
  isFingerprintResetEnabled: Boolean,
  canEditFingerprints: Boolean,
  onCannotUnlockFingerprints: (() -> Unit)? = null,
) {
  when (id) {
    NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_FINGERPRINTS ->
      showSheet(
        ManageFingerprintsOptionsSheet(
          fingerprintResetEnabled = isFingerprintResetEnabled,
          canEditFingerprints = canEditFingerprints,
          onDismiss = {
            closeSheet()
          },
          onEditFingerprints = {
            onEditFingerprints(this, originScreen, firmwareUpdateData)
          },
          onCannotUnlock = {
            onCannotUnlock(onCannotUnlockFingerprints, originScreen)
          },
          origin = originScreen
        )
      )
    NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_RECOVERY_CONTACTS -> goTo(
      TrustedContactManagementScreen(
        account = originScreen.account,
        inviteCode = null,
        onExit = { goTo(originScreen) }
      )
    )
    NavigationScreenId.NAVIGATION_SCREEN_ID_MOBILE_KEY_BACKUP,
    NavigationScreenId.NAVIGATION_SCREEN_ID_EAK_BACKUP_HEALTH,
    -> goTo(
      CloudBackupHealthDashboardScreen(account = originScreen.account, origin = originScreen)
    )
    NavigationScreenId.NAVIGATION_SCREEN_ID_UPDATE_FIRMWARE -> goTo(
      FwupScreen(
        firmwareUpdateData = firmwareUpdateData,
        onExit = { goTo(originScreen) }
      )
    )
    NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_CRITICAL_ALERTS -> goTo(
      RecoveryChannelSettingsScreen(
        account = originScreen.account,
        source = Source.SecurityHub,
        origin = originScreen
      )
    )
    NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_BIOMETRIC -> goTo(
      BiometricSettingScreen(
        fullAccount = originScreen.account,
        origin = originScreen
      )
    )
    NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_BITKEY_DEVICE -> goTo(
      screen = DeviceSettingsScreen(
        account = originScreen.account,
        originScreen = originScreen
      )
    )
    NavigationScreenId.NAVIGATION_SCREEN_ID_KEYSET_REPAIR -> goTo(
      screen = KeysetRepairScreen(
        account = originScreen.account,
        origin = originScreen
      )
    )
    NavigationScreenId.NAVIGATION_SCREEN_ID_DELAY_NOTIFY_PERIOD -> goTo(
      screen = DelayNotifyPeriodScreen(
        account = originScreen.account,
        origin = originScreen
      )
    )
    else -> Router.route = Route.NavigationDeeplink(screen = id)
  }
}

private fun Navigator.onCannotUnlock(
  onCannotUnlockFingerprints: (() -> Unit)?,
  originScreen: SecurityHubScreen,
) {
  if (onCannotUnlockFingerprints != null) {
    closeSheet()
    onCannotUnlockFingerprints()
  } else {
    goTo(
      SecurityHubScreen(
        account = originScreen.account,
        initialState = SecurityHubUiState.FingerprintResetState
      )
    )
  }
}

private fun onEditFingerprints(
  navigator: Navigator,
  originScreen: SecurityHubScreen,
  firmwareUpdateData: FirmwareData.FirmwareUpdateState,
  enrolledFingerprints: EnrolledFingerprints? = null,
) {
  navigator.goTo(
    ManagingFingerprintsScreen(
      account = originScreen.account,
      onFwUpRequired = {
        navigator.goTo(
          FwupScreen(
            firmwareUpdateData = firmwareUpdateData,
            onExit = {
              navigator.goTo(
                SecurityHubScreen(
                  account = originScreen.account
                )
              )
            }
          )
        )
      },
      entryPoint = EntryPoint.SECURITY_HUB,
      enrolledFingerprints = enrolledFingerprints,
      origin = SecurityHubScreen(
        account = originScreen.account
      )
    )
  )
}

fun SecurityAction.navigationScreenId(): NavigationScreenId =
  when (this.type()) {
    BIOMETRIC -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_BIOMETRIC
    CRITICAL_ALERTS -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_CRITICAL_ALERTS
    EEK_BACKUP -> NavigationScreenId.NAVIGATION_SCREEN_ID_EAK_BACKUP_HEALTH
    FINGERPRINTS -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_FINGERPRINTS
    INHERITANCE -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_INHERITANCE
    APP_KEY_BACKUP -> NavigationScreenId.NAVIGATION_SCREEN_ID_MOBILE_KEY_BACKUP
    SOCIAL_RECOVERY -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_RECOVERY_CONTACTS
    HARDWARE_DEVICE -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_BITKEY_DEVICE
    TRANSACTION_VERIFICATION -> NavigationScreenId.NAVIGATION_SCREEN_ID_TX_VERIFICATION_POLICY
    KEYSET_SYNC -> NavigationScreenId.NAVIGATION_SCREEN_ID_KEYSET_REPAIR
    DELAY_NOTIFY_PERIOD -> NavigationScreenId.NAVIGATION_SCREEN_ID_DELAY_NOTIFY_PERIOD
  }

fun SecurityActionRecommendation.navigationScreenId(): NavigationScreenId =
  when (this) {
    BACKUP_MOBILE_KEY -> NavigationScreenId.NAVIGATION_SCREEN_ID_MOBILE_KEY_BACKUP
    BACKUP_EAK -> NavigationScreenId.NAVIGATION_SCREEN_ID_EAK_BACKUP_HEALTH
    ADD_FINGERPRINTS -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_FINGERPRINTS
    COMPLETE_FINGERPRINT_RESET -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_FINGERPRINTS
    PROVISION_APP_KEY_TO_HARDWARE -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_FINGERPRINTS
    ADD_TRUSTED_CONTACTS -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_RECOVERY_CONTACTS
    ENABLE_CRITICAL_ALERTS, ENABLE_PUSH_NOTIFICATIONS, ENABLE_SMS_NOTIFICATIONS,
    ENABLE_EMAIL_NOTIFICATIONS,
    -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_CRITICAL_ALERTS
    ADD_BENEFICIARY -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_INHERITANCE
    SETUP_BIOMETRICS -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_BIOMETRIC
    PAIR_HARDWARE_DEVICE -> NavigationScreenId.NAVIGATION_SCREEN_ID_PAIR_DEVICE
    PROVISION_HARDWARE_DESCRIPTOR -> NavigationScreenId.NAVIGATION_SCREEN_ID_MANAGE_BITKEY_DEVICE
    UPDATE_FIRMWARE -> NavigationScreenId.NAVIGATION_SCREEN_ID_UPDATE_FIRMWARE
    ENABLE_TRANSACTION_VERIFICATION -> NavigationScreenId.NAVIGATION_SCREEN_ID_TX_VERIFICATION_POLICY
    REPAIR_KEYSET_MISMATCH -> NavigationScreenId.NAVIGATION_SCREEN_ID_KEYSET_REPAIR
  }

sealed interface SecurityHubUiState {
  /**
   * Viewing the main Security Hub screen
   */
  data object ViewingSecurityHub : SecurityHubUiState

  /**
   * Viewing the details/actions for a failed or invalid Recovery Contact setup.
   */
  data class ViewingRecoveryContactDetails(
    val contact: UnendorsedTrustedContact,
  ) : SecurityHubUiState

  /**
   * State for resetting fingerprints
   */
  data object FingerprintResetState : SecurityHubUiState

  /**
   * State for repairing a missing hardware descriptor.
   */
  data object DescriptorRepairState : SecurityHubUiState

  /**
   * State for provisioning app key
   */
  data object ProvisioningAppKeyState : SecurityHubUiState
}

/** Empty default used when SecurityActionsService hasn't emitted yet. */
private val EmptySecurityActionsWithRecommendations = SecurityActionsWithRecommendations(
  securityActions = emptyList(),
  recoveryActions = emptyList(),
  recommendations = emptyList(),
  atRiskRecommendations = emptyList()
)
