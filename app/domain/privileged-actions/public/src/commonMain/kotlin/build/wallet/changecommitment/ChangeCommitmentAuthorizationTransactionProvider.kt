package build.wallet.changecommitment

import build.wallet.nfc.NfcException
import build.wallet.nfc.TransactionFn
import build.wallet.nfc.platform.HardwareInteraction

/** Production NFC adapter; its returned interaction supports the normal W3 confirmation/polling flow. */
interface ChangeCommitmentAuthorizationTransactionProvider {
  operator fun invoke(request: ChangeCommitmentAuthorizationRequest): TransactionFn<HardwareInteraction<ChangeCommitmentAuthorization>>
}

fun NfcException.asChangeCommitmentRegistrationError(): ChangeCommitmentRegistrationError = when (this) {
  is NfcException.FeatureNotSupported -> ChangeCommitmentRegistrationError.UpgradeRequired
  is NfcException.UserDenied, is NfcException.ConfirmationNotCompleted,
  is NfcException.IOSOnly.UserCancellation -> ChangeCommitmentRegistrationError.Cancelled
  else -> ChangeCommitmentRegistrationError.HardwareFailure(this)
}
