package build.wallet.logging

/**
 * Represents various attributes that can be included by various log writers (for example Datadog
 * log writer to include "app user info").
 *
 * Note: [appSessionId] matches the `session_id` used by `EventTracker` analytics events (via
 * `AppSessionManager.getSessionId()`), and can be used to correlate logs with analytics.
 * This is distinct from Datadog's RUM session id.
 *
 * The `hardwareBattery*` fields mirror the battery telemetry from the most recent
 * `FirmwareDeviceInfo` read off the hardware (refreshed on most taps), and
 * [hardwareInfoTimeRetrieved] records when that read happened, in Unix epoch seconds. They are
 * only set while that read came from the device in [hardwareSerialNumber], so readings are never
 * attributed to a different device (e.g. during a W3 upgrade, when the old W1 is tapped after the
 * paired serial switches to the W3).
 */
data class LogWriterContext(
  val appInstallationId: String? = null,
  val appSessionId: String? = null,
  val hardwareSerialNumber: String? = null,
  val firmwareVersion: String? = null,
  val hardwareBatteryLevel: Double? = null,
  val hardwareBatteryVoltageMv: Long? = null,
  val hardwareBatteryCurrentMa: Long? = null,
  val hardwareBatteryCycleCount: Double? = null,
  val hardwareInfoTimeRetrieved: Long? = null,
)
