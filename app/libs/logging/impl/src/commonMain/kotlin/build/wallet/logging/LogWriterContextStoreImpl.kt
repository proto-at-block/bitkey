package build.wallet.logging

import build.wallet.account.analytics.AppInstallation
import build.wallet.account.analytics.AppInstallationDao
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.firmware.FirmwareDeviceInfo
import build.wallet.firmware.FirmwareDeviceInfoDao
import build.wallet.platform.app.AppSessionManager
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@BitkeyInject(AppScope::class)
class LogWriterContextStoreImpl(
  private val appInstallationDao: AppInstallationDao,
  private val appSessionManager: AppSessionManager,
  private val firmwareDeviceInfoDao: FirmwareDeviceInfoDao,
  private val appCoroutineScope: CoroutineScope,
) : LogWriterContextStore {
  private val sources = MutableStateFlow(Sources())

  override fun get(): LogWriterContext {
    val (appInstallation, deviceInfo) = sources.value
    val hardwareSerialNumber = appInstallation?.hardwareSerialNumber
    // Only report battery readings taken from the device the installation is paired with, so
    // they're never attributed to another device's serial.
    val batteryDeviceInfo = deviceInfo?.takeIf {
      hardwareSerialNumber != null && it.serial == hardwareSerialNumber
    }
    return LogWriterContext(
      appInstallationId = appInstallation?.localId,
      // Fetched dynamically (not in syncContext) because session ID can change when the app
      // returns from being backgrounded for >5 minutes.
      appSessionId = appSessionManager.getSessionId(),
      hardwareSerialNumber = hardwareSerialNumber,
      firmwareVersion = deviceInfo?.version,
      hardwareBatteryLevel = batteryDeviceInfo?.batteryCharge,
      hardwareBatteryVoltageMv = batteryDeviceInfo?.vCell,
      hardwareBatteryCurrentMa = batteryDeviceInfo?.avgCurrentMa,
      hardwareBatteryCycleCount = batteryDeviceInfo?.batteryCycleCount(),
      hardwareInfoTimeRetrieved = batteryDeviceInfo?.timeRetrieved
    )
  }

  override suspend fun syncContext() {
    // Initial one-shot sync so context is populated before Logger.configure() runs.
    appInstallationDao.getOrCreateAppInstallation().onSuccess { applyAppInstallation(it) }
    firmwareDeviceInfoDao.getDeviceInfo().onSuccess { applyFirmwareDeviceInfo(it) }

    // Launch background observers so context stays current when values change after startup
    // (e.g. hardware serial updated during pairing or cloud backup restoration).
    appCoroutineScope.launch {
      appInstallationDao.appInstallation().collect { result ->
        result.onSuccess { applyAppInstallation(it) }
      }
    }
    appCoroutineScope.launch {
      firmwareDeviceInfoDao.deviceInfo().collect { result ->
        result.onSuccess { applyFirmwareDeviceInfo(it) }
      }
    }
  }

  private fun applyAppInstallation(appInstallation: AppInstallation?) {
    sources.update { it.copy(appInstallation = appInstallation) }
  }

  private fun applyFirmwareDeviceInfo(firmwareDeviceInfo: FirmwareDeviceInfo?) {
    sources.update { it.copy(deviceInfo = firmwareDeviceInfo) }
  }

  private data class Sources(
    val appInstallation: AppInstallation? = null,
    val deviceInfo: FirmwareDeviceInfo? = null,
  )
}
