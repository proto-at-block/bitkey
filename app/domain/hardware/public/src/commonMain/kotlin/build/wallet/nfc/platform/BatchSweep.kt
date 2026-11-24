package build.wallet.nfc.platform

import okio.ByteString

/**
 * Answer of [W3NfcCommands.batchSweepGetStatus].
 */
sealed interface BatchSweepStatus {
  /**
   * The W3 firmware cannot run a batch sweep round this app knows: it does not know the command,
   * answers that the feature is not supported, or reports a newer protocol version.
   */
  data object Unsupported : BatchSweepStatus

  /** The firmware runs the batch sweep protocol version this app knows. */
  data class Supported(val status: BatchSweepRoundStatus) : BatchSweepStatus
}

/**
 * Progress of the batch sweep round stored on the W3.
 */
data class BatchSweepRoundStatus(
  /** Version of the batch sweep protocol the firmware runs. */
  val protocolVersion: UInt,
  /** Largest number of transactions the firmware accepts in one round. */
  val maxTransactions: UInt,
  /** True when a full round payload is stored. */
  val batchStored: Boolean,
  /** Number of transactions in the stored round. */
  val numTransactions: UInt,
  /** Sequence id the firmware expects in the next [W3NfcCommands.batchSweepTransfer]. */
  val nextSequenceId: UInt,
  /** True when the user approved the stored round. */
  val approved: Boolean,
  /** Time left before the approval ends, in milliseconds. */
  val approvalMsRemaining: UInt,
  /** Number of transactions signed so far. */
  val numSigned: UInt,
  /** SHA256 of the stored round payload; empty when no round is stored. */
  val roundHash: ByteString,
)

/**
 * Answer of [W3NfcCommands.batchSweepTransfer].
 */
sealed interface BatchSweepTransferResult {
  /** The firmware stored the chunk. */
  data object Success : BatchSweepTransferResult

  /**
   * The firmware rejected the whole round because the transaction at [txIndex] (zero-based)
   * failed its shape check.
   */
  data class TransactionRejected(val txIndex: UInt) : BatchSweepTransferResult
}

/**
 * One signature of a signed batch sweep round, from [W3NfcCommands.batchSweepGetSignatures].
 */
data class BatchSweepSignature(
  /** Zero-based index of the transaction in the round. */
  val txIndex: UInt,
  /** Compressed public key that produced the signature (33 bytes). */
  val pubkey: ByteString,
  /** DER-encoded ECDSA signature followed by the sighash type byte. */
  val signature: ByteString,
)
