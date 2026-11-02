package build.wallet.nfc.transaction

import app.cash.turbine.Turbine
import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.bitkey.auth.HwAuthSecp256k1PublicKeyMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.crypto.PublicKey
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue
import build.wallet.feature.flags.FingerprintResetMinFirmwareVersionFeatureFlag
import build.wallet.firmware.FirmwareDeviceInfoMock
import build.wallet.nfc.HardwareProvisionedAppKeyStatusDaoFake
import build.wallet.nfc.NfcCommandsMock
import build.wallet.nfc.NfcException
import build.wallet.nfc.NfcSession
import build.wallet.nfc.NfcSessionFake
import com.github.michaelbull.result.Ok
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import okio.ByteString
import okio.ByteString.Companion.decodeHex

class VerifyFoundHardwareTransactionProviderImplTests : FunSpec({
  val nfcSession = NfcSessionFake()
  val nfcCommands = NfcCommandsMock(turbine = turbines::create)
  val hardwareProvisionedAppKeyStatusDao = HardwareProvisionedAppKeyStatusDaoFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val minFirmwareVersionFlag = FingerprintResetMinFirmwareVersionFeatureFlag(featureFlagDao)

  // Hex-encoded so it can be decoded into the provisioning command payload.
  val appAuthKey = PublicKey<AppGlobalAuthKey>("6170702D617574682D64707562")

  val provider = VerifyFoundHardwareTransactionProviderImpl(
    hardwareProvisionedAppKeyStatusDao = hardwareProvisionedAppKeyStatusDao,
    fingerprintResetMinFirmwareVersionFeatureFlag = minFirmwareVersionFlag
  )

  beforeTest {
    nfcCommands.reset()
    hardwareProvisionedAppKeyStatusDao.reset()
    hardwareProvisionedAppKeyStatusDao.activeAccountKeys = HwAuthSecp256k1PublicKeyMock to appAuthKey
    featureFlagDao.reset()
    minFirmwareVersionFlag.reset()
  }

  test("transaction requires authentication, locks device, and shows device confirmation") {
    val transaction = provider(appGlobalAuthPublicKey = appAuthKey, onSuccess = {}, onCancel = {})

    transaction.needsAuthentication.shouldBeTrue()
    transaction.shouldLock.shouldBeTrue()
    transaction.showDeviceConfirmation.shouldBeTrue()
  }

  test("W1 on supported firmware provisions and records the app auth key") {
    val onSuccessCalls = mutableListOf<Unit>()
    val transaction = provider(
      appGlobalAuthPublicKey = appAuthKey,
      onSuccess = { onSuccessCalls += Unit },
      onCancel = {}
    )

    transaction.session(nfcSession, nfcCommands).also { transaction.onSuccess(it) }

    nfcCommands.getAuthenticationKeyCalls.awaitItem()
    nfcCommands.provisionAppAuthKeyCalls.awaitItem().shouldBe(appAuthKey.value.decodeHex())
    hardwareProvisionedAppKeyStatusDao.isKeyProvisionedForActiveAccount().shouldBe(Ok(true))
    onSuccessCalls.shouldContainExactly(Unit)
  }

  test("W1 on firmware below the minimum version does not provision") {
    nfcCommands.deviceInfoResult = FirmwareDeviceInfoMock.copy(version = "1.0.100")
    val onSuccessCalls = mutableListOf<Unit>()
    val transaction = provider(
      appGlobalAuthPublicKey = appAuthKey,
      onSuccess = { onSuccessCalls += Unit },
      onCancel = {}
    )

    transaction.session(nfcSession, nfcCommands).also { transaction.onSuccess(it) }

    nfcCommands.provisionAppAuthKeyCalls.expectNoEvents()
    hardwareProvisionedAppKeyStatusDao.isKeyProvisionedForActiveAccount().shouldBe(Ok(false))
    onSuccessCalls.shouldContainExactly(Unit)
  }

  test("empty minimum firmware version flag does not provision") {
    minFirmwareVersionFlag.setFlagValue(FeatureFlagValue.StringFlag(""))
    val transaction = provider(appGlobalAuthPublicKey = appAuthKey, onSuccess = {}, onCancel = {})

    transaction.session(nfcSession, nfcCommands).also { transaction.onSuccess(it) }

    nfcCommands.provisionAppAuthKeyCalls.expectNoEvents()
  }

  test("W3 hardware does not provision") {
    nfcCommands.deviceInfoResult = FirmwareDeviceInfoMock.copy(hwRevision = "w3a-core-evt")
    val onSuccessCalls = mutableListOf<Unit>()
    val transaction = provider(
      appGlobalAuthPublicKey = appAuthKey,
      onSuccess = { onSuccessCalls += Unit },
      onCancel = {}
    )

    transaction.session(nfcSession, nfcCommands).also { transaction.onSuccess(it) }

    nfcCommands.getAuthenticationKeyCalls.expectNoEvents()
    nfcCommands.provisionAppAuthKeyCalls.expectNoEvents()
    onSuccessCalls.shouldContainExactly(Unit)
  }

  test("locked device fails the NFC transaction with CommandErrorUnauthenticated") {
    val lockedCommands = object : NfcCommandsMock(turbine = { name -> Turbine(name = name) }) {
      override suspend fun queryAuthentication(session: NfcSession) = false
    }
    val transaction = provider(appGlobalAuthPublicKey = appAuthKey, onSuccess = {}, onCancel = {})

    shouldThrow<NfcException.CommandErrorUnauthenticated> {
      transaction.session(nfcSession, lockedCommands)
    }

    lockedCommands.provisionAppAuthKeyCalls.expectNoEvents()
  }

  test("provisioning failure still succeeds without recording the key") {
    val failingCommands = object : NfcCommandsMock(turbine = { name -> Turbine(name = name) }) {
      override suspend fun provisionAppAuthKey(
        session: NfcSession,
        appAuthKey: ByteString,
      ): Boolean = throw NfcException.CommandError(message = "boom")
    }
    val onSuccessCalls = mutableListOf<Unit>()
    val transaction = provider(
      appGlobalAuthPublicKey = appAuthKey,
      onSuccess = { onSuccessCalls += Unit },
      onCancel = {}
    )

    transaction.session(nfcSession, failingCommands).also { transaction.onSuccess(it) }

    failingCommands.getAuthenticationKeyCalls.awaitItem()
    hardwareProvisionedAppKeyStatusDao.isKeyProvisionedForActiveAccount().shouldBe(Ok(false))
    onSuccessCalls.shouldContainExactly(Unit)
  }

  test("hardware rejecting provisioning still succeeds without recording the key") {
    val rejectingCommands = object : NfcCommandsMock(turbine = { name -> Turbine(name = name) }) {
      override suspend fun provisionAppAuthKey(
        session: NfcSession,
        appAuthKey: ByteString,
      ): Boolean = false
    }
    val transaction = provider(appGlobalAuthPublicKey = appAuthKey, onSuccess = {}, onCancel = {})

    transaction.session(nfcSession, rejectingCommands).also { transaction.onSuccess(it) }

    rejectingCommands.getAuthenticationKeyCalls.awaitItem()
    hardwareProvisionedAppKeyStatusDao.isKeyProvisionedForActiveAccount().shouldBe(Ok(false))
  }

  test("cancel") {
    val onCancelCalls = mutableListOf<Unit>()

    provider(
      appGlobalAuthPublicKey = appAuthKey,
      onSuccess = {},
      onCancel = { onCancelCalls += Unit }
    ).onCancel()

    onCancelCalls.shouldContainExactly(Unit)
  }
})
