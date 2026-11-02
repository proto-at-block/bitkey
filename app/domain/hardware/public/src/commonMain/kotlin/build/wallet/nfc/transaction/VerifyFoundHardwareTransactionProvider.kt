package build.wallet.nfc.transaction

import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.crypto.PublicKey

/**
 * Provides an NFC transaction used when a customer says they found their paired hardware
 * after starting (or resuming) lost hardware recovery, e.g. after social recovery.
 *
 * The transaction proves possession of the paired hardware (the device must be unlocked and
 * pass paired-hardware verification). On W1 hardware whose firmware supports it, it also
 * provisions the current app global auth key to the hardware in the same tap, so the hardware
 * holds the app auth key that was rotated during recovery.
 *
 * Provisioning is best-effort: a provisioning failure does not fail the transaction, and the
 * Security Hub "provision app key" recommendation remains as the fallback.
 */
interface VerifyFoundHardwareTransactionProvider {
  /**
   * @param appGlobalAuthPublicKey The active app global auth public key to provision on W1 hardware.
   * @param onSuccess Called when possession of the hardware has been verified.
   * @param onCancel Called when the customer cancels the NFC session.
   */
  operator fun invoke(
    appGlobalAuthPublicKey: PublicKey<AppGlobalAuthKey>,
    onSuccess: () -> Unit,
    onCancel: () -> Unit,
  ): NfcTransaction<Unit>
}
