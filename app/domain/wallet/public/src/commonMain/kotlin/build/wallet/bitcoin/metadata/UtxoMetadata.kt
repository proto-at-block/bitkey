package build.wallet.bitcoin.metadata

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import dev.zacsweers.redacted.annotations.Redacted
import kotlinx.datetime.Instant
import kotlin.jvm.JvmInline

/**
 * Identifies a single transaction output (UTXO) that wallet metadata such as labels and
 * freeze state is attached to.
 */
data class WalletUtxoOutPoint(
  val txid: BitcoinTransactionId,
  val vout: UInt,
)

fun BdkOutPoint.toWalletUtxoOutPoint(): WalletUtxoOutPoint =
  WalletUtxoOutPoint(txid = BitcoinTransactionId(txid), vout = vout)

fun WalletUtxoOutPoint.toBdkOutPoint(): BdkOutPoint = BdkOutPoint(txid = txid.value, vout = vout)

/**
 * This outpoint with its txid in lowercase, as BDK renders txids. A restored backup can hold an
 * outpoint under another txid spelling, so compare metadata outpoints with wallet coins this way.
 */
fun WalletUtxoOutPoint.withLowercaseTxid(): WalletUtxoOutPoint =
  copy(txid = BitcoinTransactionId(txid.value.lowercase()))

/**
 * Client-generated, never-reused identifier for a [UtxoLabel].
 *
 * Generated as a random UUID via `UuidGenerator` so that labels created on different devices
 * never collide when snapshots are merged. The format is not validated: only uniqueness matters,
 * and rejecting malformed ids from restored backups would block metadata sync.
 */
@JvmInline
value class UtxoLabelId(val value: String) {
  init {
    require(value.isNotBlank()) { "UTXO label id cannot be blank." }
  }
}

/**
 * A customer-defined label that can be applied to any number of UTXOs, e.g. "Savings" or
 * "Non-KYC". Labels are a catalog: renaming a label renames it everywhere it is applied, and
 * deleting it removes it from every UTXO.
 *
 * @property inheritsToChange whether wallet-owned outputs (change, consolidation, sweep outputs)
 * created by spending a UTXO with this label also receive this label.
 */
data class UtxoLabel(
  val id: UtxoLabelId,
  @Redacted val name: String,
  val inheritsToChange: Boolean = true,
  val createdAt: Instant,
  val updatedAt: Instant,
) {
  init {
    require(name.isNotBlank()) { "UTXO label name cannot be blank." }
    require(name == name.trim()) { "UTXO label name cannot have leading or trailing whitespace." }
    require(name.length <= MAX_NAME_LENGTH) {
      "UTXO label name cannot exceed $MAX_NAME_LENGTH characters."
    }
    require(updatedAt >= createdAt) { "UTXO label updatedAt cannot be before createdAt." }
  }

  companion object {
    const val MAX_NAME_LENGTH = 64

    /** Orders labels by when they were created, so they don't reshuffle when renamed. */
    val creationOrder: Comparator<UtxoLabel> = compareBy({ it.createdAt }, { it.id.value })

    fun normalizeName(name: String): Result<String, UtxoMetadataServiceError.InvalidLabel> {
      val normalized = name.trim()
      return when {
        normalized.isBlank() ->
          Err(UtxoMetadataServiceError.InvalidLabel(message = "UTXO label name cannot be blank."))
        normalized.length > MAX_NAME_LENGTH ->
          Err(
            UtxoMetadataServiceError.InvalidLabel(
              message = "UTXO label name cannot exceed $MAX_NAME_LENGTH characters."
            )
          )
        else -> Ok(normalized)
      }
    }
  }
}

/**
 * Whether [labelId] is applied to [outPoint], as a last-writer-wins register.
 *
 * Removing a label from a UTXO is recorded as `isAssigned = false` (rather than deleting the
 * record) so that the removal syncs across devices and so that label carry-forward does not
 * re-apply a label the customer deliberately removed.
 */
data class UtxoLabelAssignment(
  val outPoint: WalletUtxoOutPoint,
  val labelId: UtxoLabelId,
  val isAssigned: Boolean,
  val updatedAt: Instant,
)

/**
 * Whether [outPoint] is frozen, as a last-writer-wins register.
 *
 * A frozen UTXO is excluded from automatic coin selection and automatic consolidation, and
 * cannot be manually selected until unfrozen. Unfreezing is recorded as `isFrozen = false`.
 */
data class UtxoFreezeState(
  val outPoint: WalletUtxoOutPoint,
  val isFrozen: Boolean,
  val updatedAt: Instant,
)
