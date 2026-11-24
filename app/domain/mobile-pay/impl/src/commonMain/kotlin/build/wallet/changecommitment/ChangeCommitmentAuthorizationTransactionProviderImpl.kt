package build.wallet.changecommitment

import bitkey.account.HardwareType
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.nfc.NfcException
import build.wallet.nfc.TransactionFn
import build.wallet.nfc.platform.ConfirmationResult
import build.wallet.nfc.platform.HardwareInteraction
import build.wallet.nfc.platform.confirmationResultMapper
import build.wallet.nfc.platform.requireW3
import build.wallet.nfc.platform.signAccessToken
import build.wallet.nfc.platform.verifyHardwareType
import build.wallet.toByteString

@BitkeyInject(AppScope::class)
class ChangeCommitmentAuthorizationTransactionProviderImpl : ChangeCommitmentAuthorizationTransactionProvider {
  override fun invoke(request: ChangeCommitmentAuthorizationRequest): TransactionFn<HardwareInteraction<ChangeCommitmentAuthorization>> =
    { session, commands ->
      val registration = request.registration
      if (!registration.window.isValid()) {
        throw NfcException.CommandError(message = "Invalid change commitment window")
      }
      commands.verifyHardwareType(session, registration.hardwareType)
      when (registration.hardwareType) {
        HardwareType.W1 -> HardwareInteraction.Completed(
          ChangeCommitmentAuthorization(request, commands.signAccessToken(session, request.accessToken))
        )
        HardwareType.W3 -> {
          val interaction = commands.requireW3(session).deriveChangeCommitment(
            session = session,
            version = 1u,
            rangeStart = registration.window.rangeStart.toUInt(),
            rangeCount = (registration.window.rangeEnd - registration.window.rangeStart).toUInt(),
            leafVersion = registration.window.leafVersion.toUInt(),
            entityId = registration.spendingKeyset.f8eSpendingKeyset.keysetId,
            nonce = request.nonce,
            tokenBinding = request.tokenBinding
          )
          // The dedicated command is confirmation-only. A synchronous success or an unrelated
          // result is not an authorized W3 registration.
          if (interaction !is HardwareInteraction.RequiresConfirmation) {
            throw NfcException.CommandError(message = "Change commitment requires device confirmation")
          }
          HardwareInteraction.RequiresConfirmation(
            handles = interaction.handles,
            mapResult = confirmationResultMapper<ChangeCommitmentAuthorization> { result ->
              val completed = interaction.mapResult.mapResult(result)
              val commitment = (completed as? HardwareInteraction.Completed<*>)?.result
                as? ConfirmationResult.DeriveChangeCommitment
                ?: throw NfcException.CommandError(message = "Expected a confirmed change commitment")
              HardwareInteraction.Completed(
                ChangeCommitmentAuthorization(
                  request, commitment.signature.toByteString().hex(),
                  ChangeCommitmentDeviceResult(commitment.root, commitment.rangeStart, commitment.rangeEnd, commitment.signature)
                )
              )
            }
          )
        }
      }
    }
}
