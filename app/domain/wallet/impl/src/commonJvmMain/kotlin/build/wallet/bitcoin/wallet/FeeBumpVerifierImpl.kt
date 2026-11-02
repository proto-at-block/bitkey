package build.wallet.bitcoin.wallet

import build.wallet.bitcoin.core.coreFfiNetwork
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.rust.core.FeeBumpOutcome
import build.wallet.rust.core.FeeBumpRequest
import build.wallet.rust.core.verifyFeeBump

@BitkeyInject(AppScope::class)
class FeeBumpVerifierImpl : FeeBumpVerifier {
  override fun verify(request: FeeBumpVerificationRequest): FeeBumpVerification {
    val rejection = when (verifyFeeBump(request.toCore())) {
      FeeBumpOutcome.APPROVED -> return FeeBumpVerification.Approved
      FeeBumpOutcome.MALFORMED_TRANSACTION -> FeeBumpRejection.MalformedTransaction
      FeeBumpOutcome.TXID_MISMATCH -> FeeBumpRejection.TxidMismatch
      FeeBumpOutcome.DUPLICATE_INPUT -> FeeBumpRejection.DuplicateInput
      FeeBumpOutcome.INVALID_OUTPOINT -> FeeBumpRejection.InvalidOutpoint
      FeeBumpOutcome.NOT_WALLET_INPUT -> FeeBumpRejection.NotWalletInput
      FeeBumpOutcome.NON_EMPTY_SCRIPT_SIG -> FeeBumpRejection.NonEmptyScriptSig
      FeeBumpOutcome.UNEXPECTED_WITNESS_SHAPE -> FeeBumpRejection.UnexpectedWitnessShape
      FeeBumpOutcome.NON_DEFAULT_SIGHASH -> FeeBumpRejection.NonDefaultSighash
      FeeBumpOutcome.INVALID_SIGNATURE -> FeeBumpRejection.InvalidSignature
      FeeBumpOutcome.MISSING_DATA -> FeeBumpRejection.MissingData
      FeeBumpOutcome.LIMIT_EXCEEDED -> FeeBumpRejection.LimitExceeded
      FeeBumpOutcome.REPLACEMENT_REJECTED -> FeeBumpRejection.ReplacementRejected
      FeeBumpOutcome.INVALID_DESCRIPTOR -> FeeBumpRejection.InvalidDescriptor
      FeeBumpOutcome.INVALID_REQUEST -> FeeBumpRejection.InvalidRequest
    }
    return FeeBumpVerification.Rejected(rejection)
  }
}

private fun FeeBumpVerificationRequest.toCore() =
  FeeBumpRequest(
    originalTxid = originalTxid,
    originalTx = originalTx.toByteArray(),
    parentTxs = parentTxs.map { it.toByteArray() },
    descriptors = listOf(
      walletDescriptor.receivingDescriptor.raw,
      walletDescriptor.changeDescriptor.raw
    ),
    network = walletDescriptor.networkType.coreFfiNetwork,
    replacement = replacementPsbt
  )
