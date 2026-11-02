package build.wallet

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build.VERSION
import android.os.Build.VERSION_CODES
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import build.wallet.analytics.v1.Action.ACTION_APP_PUSH_NOTIFICATION_OPEN
import build.wallet.di.AndroidActivityComponent
import build.wallet.logging.logInfo
import build.wallet.platform.appVariant
import build.wallet.router.Route
import build.wallet.router.Router
import build.wallet.ui.app.App
import build.wallet.ui.app.LocalAppVariant
import build.wallet.ui.theme.Theme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
  val appComponent by lazy {
    (application as BitkeyApplication).appComponent
  }

  val activityComponent by lazy {
    CoroutineScope(Dispatchers.Default).async {
      initializeActivityComponent()
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    showSplashScreen()
    drawContentBehindSystemBars()

    lifecycleScope.launch {
      // Wait for the app component to be initialized before proceeding
      val appComponent = appComponent.await()
      logAppLaunchState(savedInstanceState, application as BitkeyApplication)

      lockOrientationToPortrait()
      registerLifecycleObservers()

      maybeHideAppInLauncher()

      val activityComponent = activityComponent.await()

      activityComponent.themePreferenceService.setSystemTheme(currentSystemTheme())
      observeThemeChanges(activityComponent)

      setContent {
        val deviceInfo = remember { appComponent.deviceInfoProvider.getDeviceInfo() }
        CompositionLocalProvider(LocalAppVariant provides appVariant) {
          App(
            model = activityComponent.appUiStateMachine.model(Unit),
            deviceInfo = deviceInfo,
            accelerometer = appComponent.accelerometer,
            themePreferenceService = activityComponent.themePreferenceService,
            haptics = appComponent.haptics
          )
        }
      }

      createNotificationChannel()
      logEventIfFromNotification()

      // From a backend notification
      intent?.extras?.let {
        Router.route = Route.from(it.toMap())
      }

      // From a deeplink
      intent?.dataString?.let {
        Router.route = Route.from(it)
      }
    }
  }

  override fun onResume() {
    super.onResume()
    CoroutineScope(Dispatchers.Default).launch {
      activityComponent.await().inAppBrowserNavigator.onClose()
    }
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)

    lifecycleScope.launch {
      activityComponent.await().themePreferenceService.setSystemTheme(currentSystemTheme())
    }
  }

  // Handle deep links when the app is already open
  override fun onNewIntent(intent: Intent?) {
    super.onNewIntent(intent)
    // From a backend notification
    intent?.extras?.let {
      Router.route = Route.from(it.toMap())
    }

    // From a deeplink
    intent?.dataString?.let {
      Router.route = Route.from(it)
    }
  }

  private fun showSplashScreen() {
    // Enable support for Splash Screen API for
    // proper Android 12+ support
    installSplashScreen()
      .also {
        it.setKeepOnScreenCondition { !activityComponent.isCompleted }
      }
  }

  private fun logAppLaunchState(
    savedInstanceState: Bundle?,
    application: BitkeyApplication,
  ) {
    if (application.isFreshLaunch) {
      application.isFreshLaunch = false
      when (savedInstanceState) {
        // When our "isFreshInstance" variable is true, and savedInstance bundle is null, we know it
        // is a completely fresh launch of the app.
        null -> logInfo(tag = "app_lifecycle") { "Fresh Launch" }
        // When our "isFreshInstance" variable is true, and savedInstance bundle is not null, we
        // assume the app is launching from after a process death.
        else -> logInfo(tag = "app_lifecycle") { "Recovering from process death" }
      }
    } else {
      when (savedInstanceState) {
        // When our "isFreshInstance" variable is false, and savedInstance bundle is null, the app is
        // creating a new instance of the activity
        null -> logInfo(tag = "app_lifecycle") { "Creating activity instance" }
        // When our "isFreshInstance" variable is false, and savedInstance bundle is not null, then
        // we know the app is recovering from a configuration change.
        else -> logInfo(tag = "app_lifecycle") { "Recovering from configuration change" }
      }
    }
  }

  private suspend fun createNotificationChannel() {
    if (VERSION.SDK_INT >= VERSION_CODES.O) {
      appComponent.await().notificationChannelRepository.setupChannels()
    }
  }

  private suspend fun logEventIfFromNotification() {
    if (intent.extras?.getBoolean("notification") == true) {
      appComponent.await().eventTracker.track(ACTION_APP_PUSH_NOTIFICATION_OPEN)
    }
  }

  private fun drawContentBehindSystemBars() {
    enableEdgeToEdge()
    window.navigationBarColor = Color.TRANSPARENT
    if (VERSION.SDK_INT >= VERSION_CODES.Q) {
      window.isNavigationBarContrastEnforced = false
    }
  }

  @SuppressLint("SourceLockedOrientationActivity")
  private fun lockOrientationToPortrait() {
    requestedOrientation = SCREEN_ORIENTATION_PORTRAIT
  }

  private suspend fun registerLifecycleObservers() {
    lifecycle.apply {
      addObserver(appComponent.await().appLifecycleObserver)
    }
  }

  private suspend fun initializeActivityComponent(): AndroidActivityComponent {
    return appComponent.await().activityComponent(
      fragmentActivity = this,
      lifecycle = lifecycle
    )
  }

  private suspend fun maybeHideAppInLauncher() {
    appComponent.await().biometricPreference.isEnabled()
      .onEach { isEnabled ->
        if (VERSION.SDK_INT >= VERSION_CODES.TIRAMISU) {
          setRecentsScreenshotEnabled(!isEnabled)
        }
      }
      .launchIn(lifecycleScope)
  }

  private fun observeThemeChanges(activityComponent: AndroidActivityComponent) {
    lifecycleScope.launch {
      activityComponent.themePreferenceService.theme().collect { theme ->
        val nightMode = when (theme) {
          Theme.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
          Theme.DARK -> AppCompatDelegate.MODE_NIGHT_YES
        }
        if (AppCompatDelegate.getDefaultNightMode() != nightMode) {
          AppCompatDelegate.setDefaultNightMode(nightMode)
        }
      }
    }
  }

  private fun currentSystemTheme(): Theme {
    return when (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) {
      Configuration.UI_MODE_NIGHT_YES -> Theme.DARK
      else -> Theme.LIGHT
    }
  }
}

fun Bundle.toMap(): Map<String, Any?> {
  val map = mutableMapOf<String, Any?>()
  keySet().forEach { key ->
    map[key] = get(key)
  }
  return map
}
