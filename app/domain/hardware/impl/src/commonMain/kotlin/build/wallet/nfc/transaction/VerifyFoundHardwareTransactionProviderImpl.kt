package build.wallet.nfc.transaction

import bitkey.account.HardwareType
import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.bitkey.hardware.HwAuthPublicKey
import build.wallet.catchingResult
import build.wallet.crypto.PublicKey
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.FingerprintResetMinFirmwareVersionFeatureFlag
import build.wallet.firmware.FirmwareDeviceInfo
import build.wallet.fwup.semverToInt
import build.wallet.logging.logFailure
import build.wallet.logging.logWarn
import build.wallet.nfc.HardwareProvisionedAppKeyStatusDao
import build.wallet.nfc.NfcException
import build.wallet.nfc.NfcSession
import build.wallet.nfc.platform.NfcCommands
import build.wallet.nfc.platform.detectedDeviceInfo
import com.github.michaelbull.result.get
import com.github.michaelbull.result.onFailure
import okio.ByteString.Companion.decodeHex

@BitkeyInject(AppScope::class)
class VerifyFoundHardwareTransactionProviderImpl(
  private val hardwareProvisionedAppKeyStatusDao: HardwareProvisionedAppKeyStatusDao,
  private val fingerprintResetMinFirmwareVersionFeatureFlag:
    FingerprintResetMinFirmwareVersionFeatureFlag,
) : VerifyFoundHardwareTransactionProvider {
  override operator fun invoke(
    appGlobalAuthPublicKey: PublicKey<AppGlobalAuthKey>,
    onSuccess: () -> Unit,
    onCancel: () -> Unit,
  ) = object : NfcTransaction<Unit> {
    private var provisionedHwAuthKey: HwAuthPublicKey? = null

    override val needsAuthentication = true
    override val shouldLock = true
    override val showDeviceConfirmation = true

    override suspend fun session(
      session: NfcSession,
      commands: NfcCommands,
    ) {
      // Paired-hardware verification is handled by the NFC interceptors. We only need to
      // confirm the device is unlocked. Throw instead of returning a boolean so a locked
      // device fails the NFC transaction itself (W-17492).
      if (!commands.queryAuthentication(session)) {
        throw NfcException.CommandErrorUnauthenticated()
      }

      if (!supportsAppKeyProvisioning(commands.detectedDeviceInfo(session))) return

      // Recovery rotates the app auth key, so W1 hardware needs the new key. This is
      // best-effort: a failure here must not block the customer from confirming they found
      // their hardware; Security Hub will keep recommending provisioning as a fallback.
      catchingResult {
        val hwAuthKey = commands.getAuthenticationKey(session)
        if (commands.provisionAppAuthKey(session, appGlobalAuthPublicKey.value.decodeHex())) {
          provisionedHwAuthKey = hwAuthKey
        } else {
          logWarn { "Hardware rejected app auth key provisioning after finding hardware" }
        }
      }.onFailure { error ->
        logWarn(throwable = error) { "Failed to provision app auth key after finding hardware" }
      }
    }

    override fun onCancel() = onCancel()

    override suspend fun onSuccess(response: Unit) {
      provisionedHwAuthKey?.let { hwAuthKey ->
        hardwareProvisionedAppKeyStatusDao.recordProvisionedKey(
          hwAuthPubKey = hwAuthKey,
          appAuthPubKey = appGlobalAuthPublicKey
        ).logFailure { "Failed to record provisioned app auth key after finding hardware" }
      }

      onSuccess()
    }
  }

  /**
   * W3 hardware receives the app auth key as part of its own key verification flows, so only
   * W1 hardware on firmware that supports fingerprint reset needs the explicit provisioning
   * command. Mirrors the gating used by pairing, cloud restore, and Delay & Notify.
   */
  private fun supportsAppKeyProvisioning(deviceInfo: FirmwareDeviceInfo): Boolean {
    if (deviceInfo.hardwareType() != HardwareType.W1) return false

    val minFirmwareVersion = fingerprintResetMinFirmwareVersionFeatureFlag.flagValue().value.value
    if (minFirmwareVersion.isEmpty()) return false

    return catchingResult {
      semverToInt(deviceInfo.version) >= semverToInt(minFirmwareVersion)
    }.get() ?: false
  }
}
