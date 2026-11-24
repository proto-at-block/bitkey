package build.wallet.analytics.events

import bitkey.account.AccountConfigService
import build.wallet.account.AccountService
import build.wallet.account.AccountStatus
import build.wallet.account.analytics.AppInstallation
import build.wallet.account.analytics.AppInstallationDao
import build.wallet.analytics.events.screen.EventTrackerCountInfo
import build.wallet.analytics.events.screen.EventTrackerFingerprintScanStatsInfo
import build.wallet.analytics.events.screen.EventTrackerHardwareBatteryInfo
import build.wallet.analytics.events.screen.EventTrackerScreenInfo
import build.wallet.analytics.v1.Action
import build.wallet.analytics.v1.Action.*
import build.wallet.analytics.v1.Event
import build.wallet.analytics.v1.FingerprintScanStats
import build.wallet.analytics.v1.HardwareBatteryInfo
import build.wallet.bitkey.account.Account
import build.wallet.bitkey.account.FullAccount
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logFailure
import build.wallet.money.display.BitcoinDisplayPreferenceRepository
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.platform.app.AppSessionManager
import build.wallet.platform.device.DeviceInfoProvider
import build.wallet.platform.device.DevicePlatform
import build.wallet.platform.settings.LocaleCountryCodeProvider
import build.wallet.platform.settings.LocaleCurrencyCodeProvider
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getOr
import com.github.michaelbull.result.getOrElse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant

@BitkeyInject(AppScope::class)
class EventTrackerImpl(
  private val appCoroutineScope: CoroutineScope,
  private val clock: Clock,
  private val appDeviceIdDao: AppDeviceIdDao,
  private val deviceInfoProvider: DeviceInfoProvider,
  private val accountService: AccountService,
  private val accountConfigService: AccountConfigService,
  private val countryCodeProvider: LocaleCountryCodeProvider,
  private val eventQueue: AnalyticsEventQueue,
  private val hardwareInfoProvider: HardwareInfoProvider,
  private val appInstallationDao: AppInstallationDao,
  private val platformInfoProvider: PlatformInfoProvider,
  private val appSessionManager: AppSessionManager,
  private val eventStore: EventStore,
  private val bitcoinDisplayPreferenceRepository: BitcoinDisplayPreferenceRepository,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val localeCurrencyCodeProvider: LocaleCurrencyCodeProvider,
  private val analyticsTrackingPreference: AnalyticsTrackingPreference,
) : EventTracker {
  private sealed interface ActionType {
    data class Generic(
      val action: Action,
      val screenId: String?,
      val eventTime: Instant?,
    ) : ActionType

    data class ScreenView(val screenInfo: EventTrackerScreenInfo) : ActionType

    data class Count(val countInfo: EventTrackerCountInfo) : ActionType

    data class FingerprintScanStats(
      val fingerprintScanStatsInfo: EventTrackerFingerprintScanStatsInfo,
    ) : ActionType

    data class HardwareBattery(
      val batteryInfo: EventTrackerHardwareBatteryInfo,
    ) : ActionType
  }

  override fun track(
    action: Action,
    context: EventTrackerContext?,
    eventTime: Instant?,
  ) {
    track(
      ActionType.Generic(action, context?.name, eventTime)
    )
  }

  override fun track(eventTrackerCountInfo: EventTrackerCountInfo) {
    track(ActionType.Count(eventTrackerCountInfo))
  }

  override fun track(eventTrackerScreenInfo: EventTrackerScreenInfo) {
    // Early return if this screen should not be tracked.
    // The reason [EventTrackerScreenInfo] would still be present for the screen is because
    // it also serves as the screen's ID, so it is needed to maintain screen uniqueness,
    // especially for form screens.

    if (!eventTrackerScreenInfo.eventTrackerShouldTrack) {
      return
    }

    track(ActionType.ScreenView(eventTrackerScreenInfo))
  }

  override fun track(eventTrackerFingerprintScanStatsInfo: EventTrackerFingerprintScanStatsInfo) {
    track(ActionType.FingerprintScanStats(eventTrackerFingerprintScanStatsInfo))
  }

  override fun track(eventTrackerHardwareBatteryInfo: EventTrackerHardwareBatteryInfo) {
    track(ActionType.HardwareBattery(eventTrackerHardwareBatteryInfo))
  }

  private fun track(actionType: ActionType) {
    val action = when (actionType) {
      is ActionType.Generic -> actionType.action
      is ActionType.ScreenView -> ACTION_APP_SCREEN_IMPRESSION
      is ActionType.Count -> ACTION_APP_COUNT
      is ActionType.FingerprintScanStats -> ACTION_HW_FINGERPRINT_SCAN_STATS
      is ActionType.HardwareBattery -> ACTION_HW_BATTERY_INFO
    }

    val screenId = when (actionType) {
      is ActionType.Generic -> actionType.screenId
      is ActionType.ScreenView -> actionType.screenInfo.screenId
      is ActionType.Count -> null
      is ActionType.FingerprintScanStats -> null
      is ActionType.HardwareBattery -> null
    }

    val countId = when (actionType) {
      is ActionType.Generic -> null
      is ActionType.ScreenView -> null
      is ActionType.Count -> actionType.countInfo.counterId
      is ActionType.FingerprintScanStats -> null
      is ActionType.HardwareBattery -> null
    }

    val count = when (actionType) {
      is ActionType.Generic -> 0
      is ActionType.ScreenView -> 0
      is ActionType.Count -> actionType.countInfo.count
      is ActionType.FingerprintScanStats -> 0
      is ActionType.HardwareBattery -> 0
    }

    val fingerprintScanStats = when (actionType) {
      is ActionType.Generic -> null
      is ActionType.ScreenView -> null
      is ActionType.Count -> null
      is ActionType.FingerprintScanStats -> actionType.fingerprintScanStatsInfo.stats
      is ActionType.HardwareBattery -> null
    }

    val hardwareBatteryInfo = when (actionType) {
      is ActionType.HardwareBattery -> actionType.batteryInfo.batteryInfo
      else -> null
    }

    val eventTime = when (actionType) {
      is ActionType.Generic -> actionType.eventTime
      is ActionType.ScreenView -> null
      is ActionType.Count -> null
      is ActionType.FingerprintScanStats -> null
      is ActionType.HardwareBattery -> null
    }

    createAndLogEvent(
      action,
      screenId,
      countId,
      count,
      fingerprintScanStats,
      hardwareBatteryInfo,
      eventTime
    )
  }

  private fun createAndLogEvent(
    action: Action,
    screenId: String?,
    countId: String?,
    count: Int,
    fingerprintScanStats: FingerprintScanStats?,
    hardwareBatteryInfo: HardwareBatteryInfo?,
    eventTime: Instant?,
  ) {
    appCoroutineScope.launch {
      val account = getCurrentAccount()
      val accountId = account?.accountId?.serverId.orEmpty()
      val activeSpendingKeysetId = when (account) {
        is FullAccount -> account.keybox.activeSpendingKeyset.localId
        else -> ""
      }

      val f8eEnvironment = accountConfigService.activeOrDefaultConfig().value.f8eEnvironment

      val platformInfo = platformInfoProvider.getPlatformInfo()

      // In case of iOS we rely on a generated appDeviceId stored in the keychain.
      // Due to lack of availability of a similar solution on Android, we use ANDROID_ID instead.
      var appDeviceId = platformInfo.device_id
      if (deviceInfoProvider.getDeviceInfo().devicePlatform == DevicePlatform.IOS) {
        appDeviceId = appDeviceIdDao.getOrCreateAppDeviceIdIfNotExists().getOr("UNKNOWN")
      }
      val appInstallationId =
        appInstallationDao.getOrCreateAppInstallation()
          .logFailure { "Failed to get App Installation" }
          .getOrElse {
            AppInstallation(localId = "", hardwareSerialNumber = null)
          }.localId

      val bitcoinDisplayUnit = bitcoinDisplayPreferenceRepository.bitcoinDisplayUnit.value
      val fiatCurrencyPreference = fiatCurrencyPreferenceRepository.fiatCurrencyPreference.value

      val event =
        Event(
          event_time = (eventTime ?: clock.now()).toString(),
          session_id = appSessionManager.getSessionId(),
          account_id = accountId,
          action = action,
          country = countryCodeProvider.countryCode(),
          locale_currency = localeCurrencyCodeProvider.localeCurrencyCode().orEmpty(),
          platform_info = platformInfo,
          hw_info = hardwareInfoProvider.getHardwareInfo(),
          screen_id = screenId.orEmpty(),
          counter_id = countId.orEmpty(),
          counter_count = count,
          app_device_id = appDeviceId,
          keyset_id = activeSpendingKeysetId,
          app_installation_id = appInstallationId,
          fiat_currency_preference = fiatCurrencyPreference.textCode.code,
          bitcoin_display_preference = bitcoinDisplayUnit.name,
          fingerprint_scan_stats = fingerprintScanStats,
          hardware_battery_info = hardwareBatteryInfo
        )

      // Always add the event to the local store
      eventStore.add(event)

      // But only actually track the event if the preference is enabled
      if (analyticsTrackingPreference.get()) {
        val queueEvent = QueueAnalyticsEvent(f8eEnvironment, event)

        eventQueue.append(queueEvent)
          .logFailure { "Failed to append event to queue: $event" }
      }
    }
  }

  private suspend fun getCurrentAccount(): Account? {
    return accountService.accountStatus().first().get()?.let {
      when (it) {
        is AccountStatus.ActiveAccount -> it.account
        is AccountStatus.LiteAccountUpgradingToFullAccount -> it.onboardingAccount
        AccountStatus.NoAccount -> null
        is AccountStatus.OnboardingAccount -> it.account
      }
    }
  }
}
