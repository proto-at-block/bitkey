package build.wallet.nfc

import build.wallet.nfc.platform.ConfirmationResult

/**
 * The exception for a second-tap [ConfirmationResult] that isn't the one the command expected:
 * the confirmation is still pending, the user denied it, or the device returned another result.
 *
 * @param expectation what the command expected, e.g. "wipeDevice expected WipeDevice result".
 */
internal fun ConfirmationResult.unexpectedResultException(expectation: String): NfcException =
  when (this) {
    is ConfirmationResult.Pending -> NfcException.ConfirmationPending()
    is ConfirmationResult.Denied -> NfcException.UserDenied()
    else -> NfcException.CommandError(message = "$expectation but got: ${this::class.simpleName}")
  }
