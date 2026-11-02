package build.wallet.nfc.transaction

import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.crypto.PublicKey
import build.wallet.nfc.NfcSession
import build.wallet.nfc.platform.NfcCommands

class VerifyFoundHardwareTransactionProviderFake : VerifyFoundHardwareTransactionProvider {
  var lastAppGlobalAuthPublicKey: PublicKey<AppGlobalAuthKey>? = null

  override fun invoke(
    appGlobalAuthPublicKey: PublicKey<AppGlobalAuthKey>,
    onSuccess: () -> Unit,
    onCancel: () -> Unit,
  ): NfcTransaction<Unit> {
    lastAppGlobalAuthPublicKey = appGlobalAuthPublicKey
    return object : NfcTransaction<Unit> {
      override val needsAuthentication = true
      override val shouldLock = true
      override val showDeviceConfirmation = true

      override suspend fun session(
        session: NfcSession,
        commands: NfcCommands,
      ) = Unit

      override fun onCancel() = onCancel()

      override suspend fun onSuccess(response: Unit) = onSuccess()
    }
  }

  fun reset() {
    lastAppGlobalAuthPublicKey = null
  }
}
