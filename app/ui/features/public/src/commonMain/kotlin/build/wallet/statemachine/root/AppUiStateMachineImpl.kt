package build.wallet.statemachine.root

import androidx.compose.runtime.*
import bitkey.account.AccountConfigService
import bitkey.datadog.DatadogRumMonitor
import bitkey.ui.framework.NavigatorPresenter
import build.wallet.account.AccountService
import build.wallet.account.AccountStatus
import build.wallet.analytics.events.EventTracker
import build.wallet.analytics.events.screen.EventTrackerScreenInfo
import build.wallet.analytics.events.screen.id.GeneralEventTrackerScreenId
import build.wallet.analytics.events.screen.id.MoneyHomeEventTrackerScreenId.MONEY_HOME_RELOADING_WALLET_HISTORY
import build.wallet.bitkey.account.Account
import build.wallet.bitkey.account.FullAccount
import build.wallet.bitkey.account.LiteAccount
import build.wallet.bitkey.account.SoftwareAccount
import build.wallet.bootstrap.AppState
import build.wallet.bootstrap.LoadAppService
import build.wallet.cloud.backup.CloudBackup
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.AppUpdateModalFeatureFlag
import build.wallet.logging.logInfo
import build.wallet.mapResult
import build.wallet.onboarding.CreateFullAccountContext
import build.wallet.platform.config.AppVariant
import build.wallet.platform.device.DeviceInfoProvider
import build.wallet.platform.device.DevicePlatform
import build.wallet.platform.links.AppStoreUrlProvider
import build.wallet.platform.links.DeepLinkHandler
import build.wallet.statemachine.account.create.full.CreateAccountUiProps
import build.wallet.statemachine.account.create.full.CreateAccountUiStateMachine
import build.wallet.statemachine.account.create.lite.CreateLiteAccountUiProps
import build.wallet.statemachine.account.create.lite.CreateLiteAccountUiStateMachine
import build.wallet.statemachine.account.full.FullAccountUiProps
import build.wallet.statemachine.account.full.FullAccountUiStateMachine
import build.wallet.statemachine.core.*
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.dev.DebugMenuScreen
import build.wallet.statemachine.fwup.FwupNfcBodyModel
import build.wallet.statemachine.home.full.HomeUiProps
import build.wallet.statemachine.home.full.HomeUiStateMachine
import build.wallet.statemachine.home.lite.LiteHomeUiProps
import build.wallet.statemachine.home.lite.LiteHomeUiStateMachine
import build.wallet.statemachine.nfc.NfcBodyModel
import build.wallet.statemachine.nfc.isHardwareFakeForNfc
import build.wallet.statemachine.recovery.cloud.LiteAccountCloudBackupRestorationUiProps
import build.wallet.statemachine.recovery.cloud.LiteAccountCloudBackupRestorationUiStateMachine
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcBodyModel
import build.wallet.statemachine.settings.showDebugMenu
import build.wallet.ui.theme.Theme
import build.wallet.worker.AppWorkerExecutor
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

@BitkeyInject(ActivityScope::class)
class AppUiStateMachineImpl(
  private val appVariant: AppVariant,
  private val navigatorPresenter: NavigatorPresenter,
  private val eventTracker: EventTracker,
  private val homeUiStateMachine: HomeUiStateMachine,
  private val liteHomeUiStateMachine: LiteHomeUiStateMachine,
  private val fullAccountUiStateMachine: FullAccountUiStateMachine,
  private val createAccountUiStateMachine: CreateAccountUiStateMachine,
  private val noActiveAccountUiStateMachine: NoActiveAccountUiStateMachine,
  private val loadAppService: LoadAppService,
  private val createLiteAccountUiStateMachine: CreateLiteAccountUiStateMachine,
  private val liteAccountCloudBackupRestorationUiStateMachine:
    LiteAccountCloudBackupRestorationUiStateMachine,
  private val appWorkerExecutor: AppWorkerExecutor,
  private val accountService: AccountService,
  private val accountConfigService: AccountConfigService,
  private val datadogRumMonitor: DatadogRumMonitor,
  private val splashScreenDelay: SplashScreenDelay,
  private val welcomeToBitkeyScreenDuration: WelcomeToBitkeyScreenDuration,
  private val deviceInfoProvider: DeviceInfoProvider,
  private val appUpdateModalFeatureFlag: AppUpdateModalFeatureFlag,
  private val appStoreUrlProvider: AppStoreUrlProvider,
  private val deepLinkHandler: DeepLinkHandler,
) : AppUiStateMachine {
  /**
   * The last screen model emitted, if any.
   *
   * We keep track of this in order to only show [AppLoadingScreenModel] at the very beginning
   * of app startup, before other screens have been shown, and in order to show loading screens
   * back to back.
   */
  private var previousScreenModel: ScreenModel? = null

  private val FwupNfcBodyModel.Status.isActiveSession: Boolean
    get() =
      when (this) {
        is FwupNfcBodyModel.Status.Searching,
        is FwupNfcBodyModel.Status.InProgress,
        -> true
        is FwupNfcBodyModel.Status.LostConnection,
        is FwupNfcBodyModel.Status.Success,
        -> false
      }

  @Suppress("CyclomaticComplexMethod")
  @Composable
  override fun model(props: Unit): ScreenModel {
    LaunchedEffect("execute-app-workers") {
      appWorkerExecutor.executeAll()
    }
    val deviceInfo = remember { deviceInfoProvider.getDeviceInfo() }

    // Track whether user dismissed the update modal in this session
    var isUpdateModalDismissed by remember { mutableStateOf(false) }

    val appState by produceState<AppState?>(initialValue = null) {
      value = loadAppService.loadAppState()
    }

    val scope = rememberStableCoroutineScope()

    var isAnimatingSplashScreen by remember { mutableStateOf(previousScreenModel == null) }

    var uiState by remember(appState, isAnimatingSplashScreen) {
      if (isAnimatingSplashScreen) {
        mutableStateOf<State>(State.ShowingSplashScreen)
      } else {
        when (val currentState = appState) {
          is AppState.HasActiveFullAccount -> mutableStateOf<State>(
            State.ViewingFullAccount(
              account = currentState.account,
              isNewlyCreatedAccount = false
            )
          )
          is AppState.HasActiveSoftwareAccount -> mutableStateOf<State>(
            State.ViewingSoftwareAccount(
              account = currentState.account,
              isNewlyCreatedAccount = false
            )
          )
          is AppState.HasActiveLiteAccount -> mutableStateOf<State>(
            State.ViewingLiteAccount(currentState.account)
          )
          is AppState.OnboardingFullAccount -> mutableStateOf<State>(
            State.OnboardingFullAccount(
              account = currentState.account
            )
          )
          is AppState.LiteAccountOnboardingToFullAccount -> mutableStateOf<State>(
            State.LiteAccountOnboardingToFullAccount(
              activeAccount = currentState.activeAccount,
              onboardingAccount = currentState.onboardingAccount
            )
          )
          AppState.NoActiveAccount -> mutableStateOf<State>(State.NoActiveAccount)
          null -> mutableStateOf<State>(State.LoadingApp)
        }
      }
    }

    val childScreenModel = when (val state = uiState) {
      State.ShowingSplashScreen -> {
        LaunchedEffect("show-splash-for-animation") {
          delay(splashScreenDelay.value)
          isAnimatingSplashScreen = false
        }
        SplashScreenModel()
      }
      State.LoadingApp -> AppLoadingScreenModel()
      is State.ViewingLiteAccount -> liteHomeUiStateMachine.model(
        props = LiteHomeUiProps(
          account = state.account,
          onUpgradeComplete = { fullAccount ->
            uiState = State.ViewingFullAccount(
              account = fullAccount,
              isNewlyCreatedAccount = true
            )
          }
        )
      )
      is State.NoActiveAccount -> noActiveAccountUiStateMachine.model(
        props = NoActiveAccountUiProps(
          goToLiteAccountCreation = {
            uiState = State.CreatingLiteAccount(
              inviteCode = null,
              startIntent = StartIntent.BeTrustedContact
            )
          },
          onSoftwareWalletCreated = { swAccount ->
            uiState = State.ViewingSoftwareAccount(
              account = swAccount,
              isNewlyCreatedAccount = true
            )
          },
          onStartLiteAccountRecovery = { cloudBackup ->
            uiState = State.RecoveringLiteAccount(cloudBackup)
          },
          onStartLiteAccountCreation = { inviteCode, startIntent ->
            uiState = State.CreatingLiteAccount(inviteCode, startIntent)
          },
          onCreateFullAccount = {
            uiState = State.CreatingFullAccount
          },
          onViewFullAccount = { account ->
            uiState = State.ViewingFullAccount(
              account = account,
              isNewlyCreatedAccount = false
            )
          }
        )
      )
      is State.ViewingFullAccount -> {
        var shouldShowWelcomeScreen by remember { mutableStateOf(state.isNewlyCreatedAccount) }
        if (shouldShowWelcomeScreen) {
          WelcomeScreenModel { shouldShowWelcomeScreen = false }
        } else {
          // this mimics the legacy behavior of auto switching when going from AccountData to
          // NoActiveAccountData. This should be removed once DSMs are removed and there is proper routing
          val activeAccount = rememberActiveAccount(state.account)
          val currentAccount = activeAccount.get()
          if (currentAccount !is FullAccount) {
            uiState = State.NoActiveAccount
          }
          fullAccountUiStateMachine.model(
            props = FullAccountUiProps(
              account = (currentAccount as? FullAccount) ?: state.account,
              isNewlyCreatedAccount = state.isNewlyCreatedAccount
            )
          )
        }
      }
      is State.OnboardingFullAccount -> createAccountUiStateMachine.model(
        props = CreateAccountUiProps(
          context = CreateFullAccountContext.NewFullAccount,
          fullAccount = state.account,
          rollback = {
            /*
             * At this point there is no rollback since the account has been created in f8e and the
             * customer is completing the onboarding process
             */
          },
          onOnboardingComplete = {
            uiState = State.ViewingFullAccount(
              account = state.account,
              isNewlyCreatedAccount = true
            )
          }
        )
      )
      is State.ViewingSoftwareAccount -> HasActiveSoftwareAccountScreenModel(
        account = state.account,
        isNewlyCreatedAccount = state.isNewlyCreatedAccount
      )
      is State.RecoveringLiteAccount -> liteAccountCloudBackupRestorationUiStateMachine.model(
        props = LiteAccountCloudBackupRestorationUiProps(
          cloudBackup = state.cloudBackup,
          onLiteAccountRestored = { account ->
            scope.launch {
              accountService.setActiveAccount(account)
              uiState = State.ViewingLiteAccount(account)
            }
          },
          onExit = {
            uiState = State.NoActiveAccount
          }
        )
      )
      is State.CreatingLiteAccount -> createLiteAccountUiStateMachine.model(
        props = CreateLiteAccountUiProps(
          inviteCode = state.inviteCode,
          onAccountCreated = { account ->
            scope.launch {
              accountService.setActiveAccount(account)
              uiState = when (account) {
                is FullAccount -> State.ViewingFullAccount(account, isNewlyCreatedAccount = false)
                is LiteAccount -> State.ViewingLiteAccount(account)
                is SoftwareAccount -> State.ViewingSoftwareAccount(
                  account,
                  isNewlyCreatedAccount = false
                )
                else -> error("Unexpected account type: $account")
              }
            }
          },
          onBack = {
            uiState = State.NoActiveAccount
          },
          showBeTrustedContactIntroduction = state.inviteCode != null && state.startIntent == StartIntent.BeTrustedContact
        )
      )
      is State.LiteAccountOnboardingToFullAccount -> createAccountUiStateMachine.model(
        props = CreateAccountUiProps(
          context = CreateFullAccountContext.LiteToFullAccountUpgrade(state.activeAccount),
          fullAccount = state.onboardingAccount,
          rollback = {
            /*
             * At this point there is no rollback since the account has been created in f8e and the
             * customer is completing the onboarding process
             */
          },
          onOnboardingComplete = {
            uiState = State.ViewingFullAccount(
              account = it,
              isNewlyCreatedAccount = true
            )
          }
        )
      )
      State.CreatingFullAccount -> createAccountUiStateMachine.model(
        props = CreateAccountUiProps(
          context = CreateFullAccountContext.NewFullAccount,
          fullAccount = null,
          rollback = {
            uiState = State.NoActiveAccount
          },
          onOnboardingComplete = { account ->
            scope.launch {
              uiState = State.ViewingFullAccount(
                account = account,
                isNewlyCreatedAccount = true
              )
            }
          }
        )
      )
    }

    LogScreenModelEffect(childScreenModel)
    TrackScreenEvents(childScreenModel)

    // If we are showing the Splash screen and then try to show a loading screen,
    // continue to show the Splash screen for more seamless app startup experience
    val shouldContinueToShowSplashScreen = remember(previousScreenModel, childScreenModel) {
      val loadingBody = childScreenModel.body as? LoadingSuccessBodyModel
      (previousScreenModel?.body is SplashBodyModel) &&
        loadingBody?.state == LoadingSuccessBodyModel.State.Loading &&
        loadingBody.id != MONEY_HOME_RELOADING_WALLET_HISTORY
    }
    val screenModel =
      if (shouldContinueToShowSplashScreen) SplashScreenModel() else childScreenModel

    // Set up an app-wide handler to show the debug menu.
    var isShowingDebugMenu by remember { mutableStateOf(false) }
    if (isShowingDebugMenu) {
      return navigatorPresenter.model(
        initialScreen = DebugMenuScreen,
        onExit = { isShowingDebugMenu = false }
      )
    }

    // On iOS, NFC screens are hidden and the previous screen is preserved because the system
    // CoreNFC sheet is shown natively over it. Fake hardware has no CoreNFC sheet, but still
    // preserves the previous screen so the NFC screen's background never shows; an emulated
    // prompt bottom sheet from the NFC screen is shown over the previous screen instead.
    // Lite accounts do not carry hardware config, so dev/team Lite -> Full upgrades need
    // defaultConfig as the fake-hardware fallback while other flows use activeOrDefaultConfig.
    val accountConfig by remember { accountConfigService.activeOrDefaultConfig() }.collectAsState()
    val defaultConfig by remember { accountConfigService.defaultConfig() }.collectAsState()
    val isHardwareFake = remember(appVariant, accountConfig, defaultConfig) {
      isHardwareFakeForNfc(
        appVariant = appVariant,
        accountConfig = accountConfig,
        defaultConfig = defaultConfig
      )
    }

    val isNfcScreen = (screenModel.body as? NfcBodyModel)?.showNativeSheetOnIos == true ||
      ((screenModel.body as? FwupNfcBodyModel)?.showNativeSheetOnIos == true &&
        (screenModel.body as? FwupNfcBodyModel)?.status?.isActiveSession == true) ||
      (screenModel.body as? SignTransactionNfcBodyModel)?.showNativeSheetOnIos == true

    val shouldPreservePreviousScreenForPlatformNfc =
      deviceInfo.devicePlatform == DevicePlatform.IOS && isNfcScreen

    val targetModel = when {
      shouldPreservePreviousScreenForPlatformNfc -> {
        val emulatedPromptSheet = screenModel.bottomSheetModel.takeIf { isHardwareFake }
        when (val preservedScreenModel = previousScreenModel) {
          null -> screenModel
          else ->
            emulatedPromptSheet?.let { preservedScreenModel.copy(bottomSheetModel = it) }
              ?: preservedScreenModel
        }
      }
      else -> {
        previousScreenModel = screenModel
        screenModel
      }
    }

    // Check if app update modal should be shown
    val isAppUpdateModalEnabled by remember { appUpdateModalFeatureFlag.flagValue() }.collectAsState()
    val shouldShowAppUpdateModal = isAppUpdateModalEnabled.value && !isUpdateModalDismissed
    val finalModel = when {
      shouldShowAppUpdateModal -> {
        ScreenModel(
          body = AppUpdateModalBodyModel(
            onUpdate = {
              deepLinkHandler.openDeeplink(appStoreUrlProvider.getAppStoreUrl(), null)
            },
            onCancel = {
              isUpdateModalDismissed = true
            }
          )
        )
      }
      else -> targetModel
    }

    return when {
      appVariant.showDebugMenu && !shouldShowAppUpdateModal ->
        finalModel.copy(onTwoFingerDoubleTap = { isShowingDebugMenu = true })
      else -> finalModel
    }
  }

  @Composable
  private fun HasActiveSoftwareAccountScreenModel(
    account: SoftwareAccount,
    isNewlyCreatedAccount: Boolean,
  ): ScreenModel {
    var shouldShowWelcomeScreen by remember { mutableStateOf(isNewlyCreatedAccount) }
    return if (shouldShowWelcomeScreen) {
      WelcomeScreenModel { shouldShowWelcomeScreen = false }
    } else {
      homeUiStateMachine.model(
        props = HomeUiProps(
          account = account
        )
      )
    }
  }

  @Composable
  private fun rememberActiveAccount(account: FullAccount? = null): Result<Account?, Error> {
    return remember {
      accountService.accountStatus()
        .mapResult { (it as? AccountStatus.ActiveAccount)?.account }
        // Software and lite accounts do not rely on the account DSM; filter them out so that this DSM
        // does not reset app state when a software account is activated.
        .filterNot { it.get() is SoftwareAccount || it.get() is LiteAccount }
        .distinctUntilChanged()
    }.collectAsState(Ok(account)).value
  }

  @Composable
  private fun WelcomeScreenModel(onComplete: () -> Unit): ScreenModel {
    val currentOnComplete by rememberUpdatedState(onComplete)
    LaunchedEffect("show-welcome-screen") {
      delay(welcomeToBitkeyScreenDuration.value)
      currentOnComplete()
    }
    return LoadingSuccessBodyModel(
      id = null,
      message = "Welcome to Bitkey",
      state = LoadingSuccessBodyModel.State.Success
    ).asRootScreen()
  }

  @Composable
  private fun AppLoadingScreenModel(): ScreenModel {
    // Determine which loading screen to show for overall app loading based on
    // what is currently on the screen. We only want the splash screen to show
    // at the very beginning. Otherwise, we want to try and optimize loading
    // screens together, or else show a distinct "loading_app" loading screen.
    return when (val previousScreenModel = previousScreenModel) {
      null -> SplashScreenModel()
      else ->
        when {
          previousScreenModel.body is SplashBodyModel ||
            (previousScreenModel.body as? LoadingSuccessBodyModel)?.state ==
            LoadingSuccessBodyModel.State.Loading
          ->
            previousScreenModel

          else ->
            LoadingSuccessBodyModel(
              id = GeneralEventTrackerScreenId.LOADING_APP,
              state = LoadingSuccessBodyModel.State.Loading
            ).asRootScreen()
        }
    }
  }

  @Composable
  private fun SplashScreenModel(): ScreenModel =
    SplashBodyModel(
      bitkeyWordMarkAnimationDelay = 700.milliseconds,
      bitkeyWordMarkAnimationDuration = 500.milliseconds
    ).asRootFullScreen(theme = Theme.DARK)

  /**
   * Logs screen transitions as breadcrumbstate.
   */
  @Composable
  private fun LogScreenModelEffect(screenModel: ScreenModel) {
    DisposableEffect(screenModel.key) {
      if (screenModel.eventInfoToTrack()?.eventTrackerShouldTrack != false) {
        logInfo(
          tag = "Screen" // This tag is used by a Datadog dashboard.
        ) {
          "bodyName=${screenModel.body::class.qualifiedName} screenId=${screenModel.eventInfoToTrack()?.screenId}"
        }
      }

      onDispose { }
    }
  }

  /**
   * Track screen transitions as events.
   *
   * If there is an overlay (a bottom sheet), will use overlay's event info to track.
   * Otherwise, will use screen body's event info to track, if any.
   *
   * The idea is to track the screen that is most visible to the user. If an overlay gets
   * closed, the screen body will be tracked again.
   */
  @Composable
  private fun TrackScreenEvents(screenModel: ScreenModel) {
    val eventInfoToTrack = screenModel.eventInfoToTrack()
    eventInfoToTrack?.let {
      DisposableEffect("track-screen-event", eventInfoToTrack) {
        eventTracker.track(eventInfoToTrack)

        // Log the screens as RUM Views. This allows us to better understand user sessions, such as
        // through funnels.
        if (eventInfoToTrack.eventTrackerShouldTrack) {
          datadogRumMonitor.startView(key = eventInfoToTrack.screenId)
        }

        onDispose {
          if (eventInfoToTrack.eventTrackerShouldTrack) {
            datadogRumMonitor.stopView(key = eventInfoToTrack.screenId)
          }
        }
      }
    }

    val errorData = screenModel.errorDataToTrack()
    errorData?.let {
      LaunchedEffect("track-error-data", errorData) {
        errorData.log()
      }
    }
  }

  private fun ScreenModel.eventInfoToTrack(): EventTrackerScreenInfo? {
    // If there is an overlay (a bottom sheet), use it for the screen info.
    // Otherwise, use the body of the overall screen model.
    return when (bottomSheetModel) {
      null -> body.eventTrackerScreenInfo
      else -> bottomSheetModel?.body?.eventTrackerScreenInfo
    }
  }

  private fun ScreenModel.errorDataToTrack(): ErrorData? {
    // If there is an overlay (a bottom sheet), use it for the screen info.
    // Otherwise, use the body of the overall screen model.
    return when (bottomSheetModel) {
      null -> body.errorData()
      else -> bottomSheetModel?.body?.errorData()
    }
  }

  private fun BodyModel.errorData(): ErrorData? =
    when (this) {
      is FormBodyModel -> errorData
      else -> null
    }
}

private sealed interface State {
  data object ShowingSplashScreen : State

  data object LoadingApp : State

  data class OnboardingFullAccount(
    val account: FullAccount,
  ) : State

  data class LiteAccountOnboardingToFullAccount(
    val activeAccount: LiteAccount,
    val onboardingAccount: FullAccount,
  ) : State

  data class ViewingFullAccount(
    val account: FullAccount,
    val isNewlyCreatedAccount: Boolean,
  ) : State

  data class ViewingSoftwareAccount(
    val account: SoftwareAccount,
    val isNewlyCreatedAccount: Boolean,
  ) : State

  data class ViewingLiteAccount(
    val account: LiteAccount,
  ) : State

  data object NoActiveAccount : State

  data class RecoveringLiteAccount(val cloudBackup: CloudBackup) : State

  data class CreatingLiteAccount(val inviteCode: String?, val startIntent: StartIntent) : State

  data object CreatingFullAccount : State
}
