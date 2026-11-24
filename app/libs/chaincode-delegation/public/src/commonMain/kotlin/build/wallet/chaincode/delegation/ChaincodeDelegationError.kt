package build.wallet.chaincode.delegation

sealed class ChaincodeDelegationError(
  override val cause: Throwable?,
  override val message: String?,
) : Error(message, cause) {
  class KeyDerivation(
    cause: Throwable?,
    message: String?,
  ) : ChaincodeDelegationError(cause, message)

  class InvalidPsbt(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class KeyMismatch(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class TweakComputation(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class PublicKeyExtraction(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class UnknownKey(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class ActiveKeyboxUnavailable(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class AppSpendingPrivateKeyMissing(
    cause: Throwable?,
    message: String?,
  ) : ChaincodeDelegationError(cause, message)

  class ServerRootXpubMissing(
    cause: Throwable?,
    message: String?,
  ) : ChaincodeDelegationError(cause, message)

  class XpubChaincodeExtraction(
    cause: Throwable?,
    message: String?,
  ) : ChaincodeDelegationError(cause, message)

  class ChangeCommitmentMissing(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class ChangeCommitmentInvalidState(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class ChangeCommitmentRootMismatch(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class ChangeCommitmentOutOfWindow(
    val index: Long,
    val rangeStart: Long,
    val rangeEnd: Long,
    cause: Throwable?,
    message: String?,
  ) : ChaincodeDelegationError(cause, message)

  class ChangeCommitmentInvalidOutput(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)

  class Unknown(cause: Throwable?, message: String?) : ChaincodeDelegationError(cause, message)
}
