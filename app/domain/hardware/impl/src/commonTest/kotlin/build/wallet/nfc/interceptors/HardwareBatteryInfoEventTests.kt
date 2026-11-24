package build.wallet.nfc.interceptors

import bitkey.account.HardwareType
import build.wallet.analytics.events.EventTrackerMock
import build.wallet.analytics.events.TrackedAction
import build.wallet.analytics.v1.Action.ACTION_HW_BATTERY_INFO
import build.wallet.analytics.v1.HardwareBatteryInfo
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.FirmwareCommsLoggingFeatureFlag
import build.wallet.firmware.FirmwareCommsLogBufferFake
import build.wallet.firmware.FirmwareDeviceInfoDaoFake
import build.wallet.firmware.FirmwareDeviceInfoMock
import build.wallet.firmware.FirmwareTelemetryUploader
import build.wallet.firmware.TelemetryIdentifiers
import build.wallet.nfc.NfcCommandsMock
import build.wallet.nfc.NfcSession
import build.wallet.nfc.NfcSessionFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import okio.ByteString

class HardwareBatteryInfoEventTests : FunSpec({
  val eventTracker = EventTrackerMock(turbines::create)
  val nfcCommands = NfcCommandsMock(turbines::create)

  val telemetry = collectFirmwareTelemetry(
    firmwareDeviceInfoDao = FirmwareDeviceInfoDaoFake(),
    firmwareTelemetryUploader = NoopBatteryTestTelemetryUploader,
    firmwareCommsLogBuffer = FirmwareCommsLogBufferFake(),
    firmwareCommsLoggingFeatureFlag = FirmwareCommsLoggingFeatureFlag(FeatureFlagDaoFake()),
    eventTracker = eventTracker
  )
  val effect: NfcEffect = { _, _ -> }

  val deviceInfo = FirmwareDeviceInfoMock.copy(
    batteryCharge = 37.0,
    vCell = 3700,
    avgCurrentMa = -12,
    batteryCycles = 400
  )

  beforeTest {
    nfcCommands.deviceInfoResult = deviceInfo
  }

  test("maps the battery readings, in whole cycles, and the tapped device's identity") {
    deviceInfo.toHardwareBatteryEventInfo().batteryInfo shouldBe
      HardwareBatteryInfo(
        battery_level = 37.0,
        voltage_mv = 3700,
        current_ma = -12,
        cycle_count = 4.0,
        hw_serial_number = "fakeS203serial",
        firmware_version = "1.2.3"
      )
  }

  test("tracks the battery readings after a tap") {
    telemetry.invoke(effect)(NfcSessionFake(), nfcCommands)

    nfcCommands.getDeviceInfoCalls.awaitItem()
    eventTracker.eventCalls.awaitItem() shouldBe
      TrackedAction(
        action = ACTION_HW_BATTERY_INFO,
        hardwareBatteryInfo = deviceInfo.toHardwareBatteryEventInfo().batteryInfo
      )
  }

  test("does not track battery readings when the session skips firmware telemetry") {
    val session = NfcSessionFake(
      NfcSession.Parameters(
        isHardwareFake = true,
        hardwareType = HardwareType.W1,
        needsAuthentication = true,
        shouldLock = true,
        skipFirmwareTelemetry = true,
        nfcFlowName = "test",
        requirePairedHardware = NfcSession.RequirePairedHardware.NotRequired,
        maxNfcRetryAttempts = 3,
        onTagConnected = {},
        onTagDisconnected = {},
        asyncNfcSigning = false
      )
    )

    telemetry.invoke(effect)(session, nfcCommands)

    // No device info read and no event; the turbines extension fails on unconsumed calls.
  }
})

private object NoopBatteryTestTelemetryUploader : FirmwareTelemetryUploader {
  override fun addEvents(
    events: ByteString,
    identifiers: TelemetryIdentifiers,
  ) = Unit

  override fun addCoredump(
    coredump: ByteString,
    identifiers: TelemetryIdentifiers,
  ) = Unit
}
