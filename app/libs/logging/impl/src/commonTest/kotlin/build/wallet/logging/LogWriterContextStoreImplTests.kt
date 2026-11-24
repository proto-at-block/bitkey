package build.wallet.logging

import build.wallet.account.analytics.AppInstallation
import build.wallet.account.analytics.AppInstallationDaoMock
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.turbines
import build.wallet.firmware.FirmwareDeviceInfoDaoMock
import build.wallet.firmware.FirmwareDeviceInfoMock
import build.wallet.platform.app.AppSessionManagerFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class LogWriterContextStoreImplTests : FunSpec({
  val firmwareDeviceInfoDao = FirmwareDeviceInfoDaoMock(turbines::create)

  beforeTest {
    firmwareDeviceInfoDao.reset()
  }

  test("get includes current app session id") {
    val store =
      LogWriterContextStoreImpl(
        appInstallationDao = AppInstallationDaoMock(),
        appSessionManager = AppSessionManagerFake(sessionId = "session-1"),
        firmwareDeviceInfoDao = firmwareDeviceInfoDao,
        appCoroutineScope = createBackgroundScope()
      )

    store.get().appSessionId shouldBe "session-1"
  }

  test("get preserves synced context values") {
    val appInstallationDao =
      AppInstallationDaoMock().apply {
        appInstallation =
          AppInstallation(
            localId = "install-1",
            hardwareSerialNumber = FirmwareDeviceInfoMock.serial
          )
      }
    val appSessionManager = AppSessionManagerFake(sessionId = "session-1")
    firmwareDeviceInfoDao.setDeviceInfo(FirmwareDeviceInfoMock)

    val store =
      LogWriterContextStoreImpl(
        appInstallationDao = appInstallationDao,
        appSessionManager = appSessionManager,
        firmwareDeviceInfoDao = firmwareDeviceInfoDao,
        appCoroutineScope = createBackgroundScope()
      )

    store.syncContext()

    store.get().shouldBe(
      LogWriterContext(
        appInstallationId = "install-1",
        appSessionId = "session-1",
        hardwareSerialNumber = FirmwareDeviceInfoMock.serial,
        firmwareVersion = "1.2.3",
        hardwareBatteryLevel = 89.45,
        hardwareBatteryVoltageMv = 1000,
        hardwareBatteryCurrentMa = 2,
        hardwareBatteryCycleCount = 0.91,
        hardwareInfoTimeRetrieved = 1691787589
      )
    )
  }

  test("get reflects updated app session id") {
    val appSessionManager = AppSessionManagerFake(sessionId = "session-1")
    val store =
      LogWriterContextStoreImpl(
        appInstallationDao = AppInstallationDaoMock(),
        appSessionManager = appSessionManager,
        firmwareDeviceInfoDao = firmwareDeviceInfoDao,
        appCoroutineScope = createBackgroundScope()
      )

    store.get().appSessionId shouldBe "session-1"

    appSessionManager.currentSessionId = "session-2"

    store.get().appSessionId shouldBe "session-2"
  }

  test("context updates reactively when hardware serial number changes") {
    val appInstallationDao =
      AppInstallationDaoMock().apply {
        appInstallation =
          AppInstallation(
            localId = "install-1",
            hardwareSerialNumber = null
          )
      }

    val store =
      LogWriterContextStoreImpl(
        appInstallationDao = appInstallationDao,
        appSessionManager = AppSessionManagerFake(sessionId = "session-1"),
        firmwareDeviceInfoDao = firmwareDeviceInfoDao,
        appCoroutineScope = createBackgroundScope()
      )

    store.syncContext()
    store.get().hardwareSerialNumber shouldBe null

    // Simulate serial update (e.g. after pairing or cloud backup restoration)
    appInstallationDao.appInstallation =
      AppInstallation(
        localId = "install-1",
        hardwareSerialNumber = "new-serial"
      )

    store.get().hardwareSerialNumber shouldBe "new-serial"
  }

  test("context updates reactively when firmware version changes") {
    val store =
      LogWriterContextStoreImpl(
        appInstallationDao = AppInstallationDaoMock(),
        appSessionManager = AppSessionManagerFake(sessionId = "session-1"),
        firmwareDeviceInfoDao = firmwareDeviceInfoDao,
        appCoroutineScope = createBackgroundScope()
      )

    store.syncContext()
    store.get().firmwareVersion shouldBe null

    firmwareDeviceInfoDao.setDeviceInfo(FirmwareDeviceInfoMock)

    store.get().firmwareVersion shouldBe "1.2.3"
  }

  test("context updates reactively when hardware battery telemetry changes") {
    val appInstallationDao =
      AppInstallationDaoMock().apply {
        appInstallation =
          AppInstallation(
            localId = "install-1",
            hardwareSerialNumber = FirmwareDeviceInfoMock.serial
          )
      }
    val store =
      LogWriterContextStoreImpl(
        appInstallationDao = appInstallationDao,
        appSessionManager = AppSessionManagerFake(sessionId = "session-1"),
        firmwareDeviceInfoDao = firmwareDeviceInfoDao,
        appCoroutineScope = createBackgroundScope()
      )

    store.syncContext()
    store.get().hardwareBatteryLevel shouldBe null

    firmwareDeviceInfoDao.setDeviceInfo(
      FirmwareDeviceInfoMock.copy(
        batteryCharge = 37.5,
        vCell = 3700,
        avgCurrentMa = -12,
        batteryCycles = 400,
        timeRetrieved = 1785659613
      )
    )

    val context = store.get()
    context.hardwareBatteryLevel shouldBe 37.5
    context.hardwareBatteryVoltageMv shouldBe 3700
    context.hardwareBatteryCurrentMa shouldBe -12
    context.hardwareBatteryCycleCount shouldBe 4.0
    context.hardwareInfoTimeRetrieved shouldBe 1785659613
  }

  test("omits battery telemetry read from a device other than the paired one") {
    // E.g. W3 upgrade: the installation serial switches to the W3 while the latest device info
    // is still from the old W1.
    val appInstallationDao =
      AppInstallationDaoMock().apply {
        appInstallation =
          AppInstallation(
            localId = "install-1",
            hardwareSerialNumber = "w3-serial"
          )
      }
    firmwareDeviceInfoDao.setDeviceInfo(FirmwareDeviceInfoMock.copy(serial = "w1-serial"))
    val store =
      LogWriterContextStoreImpl(
        appInstallationDao = appInstallationDao,
        appSessionManager = AppSessionManagerFake(sessionId = "session-1"),
        firmwareDeviceInfoDao = firmwareDeviceInfoDao,
        appCoroutineScope = createBackgroundScope()
      )

    store.syncContext()

    store.get().shouldBe(
      LogWriterContext(
        appInstallationId = "install-1",
        appSessionId = "session-1",
        hardwareSerialNumber = "w3-serial",
        firmwareVersion = "1.2.3"
      )
    )

    // A read from the paired W3 brings the battery telemetry back.
    firmwareDeviceInfoDao.setDeviceInfo(FirmwareDeviceInfoMock.copy(serial = "w3-serial"))

    store.get().hardwareBatteryLevel shouldBe FirmwareDeviceInfoMock.batteryCharge
  }

  test("omits battery telemetry when no hardware is paired") {
    firmwareDeviceInfoDao.setDeviceInfo(FirmwareDeviceInfoMock)
    val store =
      LogWriterContextStoreImpl(
        appInstallationDao = AppInstallationDaoMock(),
        appSessionManager = AppSessionManagerFake(sessionId = "session-1"),
        firmwareDeviceInfoDao = firmwareDeviceInfoDao,
        appCoroutineScope = createBackgroundScope()
      )

    store.syncContext()

    store.get().hardwareBatteryLevel shouldBe null
  }
})
