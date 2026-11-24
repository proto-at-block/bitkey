package build.wallet.recovery.sweep.history

import build.wallet.bitcoin.transactions.BitcoinTransactionId
import kotlinx.datetime.Instant

/**
 * One transaction a recovery broadcast: a coin it moved from an old keyset to the recovery's
 * keyset. Kept after the sweep's rounds are deleted, so Activity can show a recovery as one entry.
 */
data class RecoveryTransaction(
  val txid: BitcoinTransactionId,
  /** The f8e keyset id of the old keyset the coin left. */
  val sourceKeysetId: String,
  /** The f8e keyset id of the keyset the recovery moved the coin to. */
  val destinationKeysetId: String,
  /** What the destination received, without the fee. */
  val amountSats: ULong,
  val feeSats: ULong,
  /** When the recovery broadcast it, or when it confirmed for one rebuilt from the chain. */
  val broadcastAt: Instant,
  /** Why it was sent, or null for one rebuilt from the chain, which doesn't say. */
  val reason: RecoveryTransactionReason?,
)

/** Why a transaction moved a coin from an old keyset to another of the account's keysets. */
enum class RecoveryTransactionReason {
  /** A recovery after losing the app or the hardware. */
  RECOVERY,

  /** A sweep the customer started from a prompt to move an old keyset's coins. */
  PROMPT,

  /** A private wallet migration. */
  MIGRATION,

  /** A W3 hardware upgrade. */
  UPGRADE,
}
