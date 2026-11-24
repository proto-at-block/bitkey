package build.wallet.nfc.interceptors

import build.wallet.analytics.events.screen.EventTrackerHardwareBatteryInfo
import build.wallet.analytics.v1.HardwareBatteryInfo
import build.wallet.firmware.FirmwareDeviceInfo

/**
 * Converts the battery readings in [FirmwareDeviceInfo] into an analytics event.
 *
 * This event is how battery data from devices in the field reaches Snowflake, where it is used to
 * investigate battery drain reports. The serial number and firmware version come from the same
 * device info read, so the event is attributed to the device that was actually tapped.
 */
internal fun FirmwareDeviceInfo.toHardwareBatteryEventInfo() =
  EventTrackerHardwareBatteryInfo(
    batteryInfo = HardwareBatteryInfo(
      battery_level = batteryCharge,
      voltage_mv = vCell.toInt(),
      current_ma = avgCurrentMa.toInt(),
      cycle_count = batteryCycleCount(),
      hw_serial_number = serial,
      firmware_version = version
    )
  )
