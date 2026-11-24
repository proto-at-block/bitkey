package build.wallet.analytics.events.screen

import build.wallet.analytics.v1.HardwareBatteryInfo

/**
 * Information related to [ACTION_HW_BATTERY_INFO] events.
 */
data class EventTrackerHardwareBatteryInfo(
  val batteryInfo: HardwareBatteryInfo,
)
