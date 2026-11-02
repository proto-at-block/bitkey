package build.wallet.bitcoin.wallet

import dev.zacsweers.redacted.annotations.Redacted
import okio.ByteString

/**
 * Checks a Speed Up replacement before the wallet signs it.
 *
 * Speed Up only signs a replacement for an original this wallet signed. The verifier approves a
 * replacement only if it spends every input of the original and the wallet's keys signed the
 * original, checked locally from the original's bytes, its parents and the wallet's descriptors.
 * Missing or invalid evidence prevents signing. The replacement's outputs and fee are trusted to
 * be what BDK built.
 */
interface FeeBumpVerifier {
  fun verify(request: FeeBumpVerificationRequest): FeeBumpVerification
}

@Redacted
data class FeeBumpVerificationRequest(
  /** The txid the wallet has on record for the original. */
  val originalTxid: String,
  /** The original transaction, consensus-serialized with witnesses. */
  val originalTx: ByteString,
  /** Consensus-serialized transactions whose outputs the original spends. */
  val parentTxs: List<ByteString>,
  /** The wallet whose receive and change descriptors the original's scripts derive from. */
  val walletDescriptor: WalletDescriptor,
  /**
   * The unsigned replacement, base64-encoded. BDK gives the BIP32 derivation of each wallet input,
   * which the verifier uses to find the original's scripts in [walletDescriptor].
   */
  val replacementPsbt: String,
)

sealed interface FeeBumpVerification {
  data object Approved : FeeBumpVerification

  /** The wallet must not sign the replacement. */
  data class Rejected(val reason: FeeBumpRejection) : FeeBumpVerification
}

/** The check a replacement failed. Says nothing about the transactions. */
enum class FeeBumpRejection {
  MalformedTransaction,
  TxidMismatch,
  DuplicateInput,
  InvalidOutpoint,
  NotWalletInput,
  NonEmptyScriptSig,
  UnexpectedWitnessShape,
  NonDefaultSighash,
  InvalidSignature,
  MissingData,
  LimitExceeded,
  ReplacementRejected,
  InvalidDescriptor,
  InvalidRequest,

  /** The wallet could not gather the original, its parents or its descriptors. */
  EvidenceUnavailable,
}

/** Returned instead of a signed replacement that the [FeeBumpVerifier] rejected. */
class FeeBumpVerificationError(val reason: FeeBumpRejection) :
  Error("Fee bump failed verification: $reason")
