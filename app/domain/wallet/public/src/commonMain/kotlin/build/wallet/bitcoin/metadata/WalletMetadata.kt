package build.wallet.bitcoin.metadata

import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitkey.f8e.AccountId
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import dev.zacsweers.redacted.annotations.Redacted
import kotlinx.datetime.Instant
import kotlin.jvm.JvmInline

/**
 * Identifies the account that wallet metadata (e.g. transaction notes) belongs to.
 *
 * Wraps the account's server id so that metadata storage is keyed consistently
 * regardless of the [AccountId] subtype it originated from.
 */
@JvmInline
value class WalletMetadataAccountId(val value: String) {
  init {
    require(value.isNotBlank()) { "Account id cannot be blank." }
  }

  companion object {
    fun fromAccountId(accountId: AccountId): WalletMetadataAccountId =
      WalletMetadataAccountId(accountId.serverId)
  }
}

/**
 * Records the deletion of a piece of wallet metadata so that deletions can be
 * propagated when metadata is later synced or backed up (see the server backup work
 * stacked on this change). Written by the DAO whenever a note is deleted.
 */
sealed interface WalletMetadataTombstone {
  val deletedAt: Instant

  data class DeletedTransactionNote(
    val transactionId: BitcoinTransactionId,
    override val deletedAt: Instant,
  ) : WalletMetadataTombstone

  /**
   * Records that a [UtxoLabel] was deleted. Label deletion is terminal: label ids are never
   * reused, so a tombstoned label (and every assignment of it) is dropped on merge regardless
   * of timestamps.
   */
  data class DeletedUtxoLabel(
    val labelId: UtxoLabelId,
    override val deletedAt: Instant,
  ) : WalletMetadataTombstone
}

/**
 * A customer-authored note attached to an on-chain transaction.
 *
 * The note content is customer-controlled and potentially sensitive (it can name
 * counterparties, amounts, or purposes), so the type is [Redacted] from `toString()`.
 */
@Redacted
data class TransactionNote(
  val transactionId: BitcoinTransactionId,
  val note: String,
  val createdAt: Instant,
  val updatedAt: Instant,
) {
  init {
    require(note.isNotBlank()) { "Transaction note cannot be blank." }
    require(note.length <= MAX_NOTE_LENGTH) {
      "Transaction note cannot exceed $MAX_NOTE_LENGTH characters."
    }
    require(updatedAt >= createdAt) {
      "Transaction note updatedAt cannot be before createdAt."
    }
  }

  companion object {
    const val MAX_NOTE_LENGTH = 1024

    /**
     * Normalizes raw customer input into a valid note value, or returns
     * [TransactionNoteServiceError.InvalidNote] when the input cannot be a valid note.
     *
     * Shared by production implementations and fakes so validation rules cannot drift.
     */
    fun normalize(note: String): Result<String, TransactionNoteServiceError.InvalidNote> {
      val normalized = note.trim()
      return when {
        normalized.isBlank() ->
          Err(
            TransactionNoteServiceError.InvalidNote(
              message = "Transaction note cannot be blank."
            )
          )
        normalized.length > MAX_NOTE_LENGTH ->
          Err(
            TransactionNoteServiceError.InvalidNote(
              message = "Transaction note cannot exceed $MAX_NOTE_LENGTH characters."
            )
          )
        else -> Ok(normalized)
      }
    }
  }
}

/**
 * A point-in-time wallet metadata set used for account-level backup and restore.
 *
 * The snapshot is version-agnostic: the backup wire format version is chosen when the snapshot
 * is encoded, based on which record types it contains.
 */
data class WalletMetadataSnapshot(
  val accountId: WalletMetadataAccountId,
  val transactionNotes: Set<TransactionNote> = emptySet(),
  val tombstones: Set<WalletMetadataTombstone> = emptySet(),
  val utxoLabels: Set<UtxoLabel> = emptySet(),
  val labelAssignments: Set<UtxoLabelAssignment> = emptySet(),
  val freezeStates: Set<UtxoFreezeState> = emptySet(),
  val updatedAt: Instant = walletMetadataUpdatedAt(
    transactionNotes = transactionNotes,
    tombstones = tombstones,
    utxoLabels = utxoLabels,
    labelAssignments = labelAssignments,
    freezeStates = freezeStates
  ) ?: Instant.fromEpochMilliseconds(0),
) {
  /** Whether this snapshot contains any coin control records (labels, assignments, freezes). */
  val hasCoinControlMetadata: Boolean
    get() = utxoLabels.isNotEmpty() ||
      labelAssignments.isNotEmpty() ||
      freezeStates.isNotEmpty() ||
      tombstones.any { it is WalletMetadataTombstone.DeletedUtxoLabel }
}

fun walletMetadataUpdatedAt(
  transactionNotes: Set<TransactionNote>,
  tombstones: Set<WalletMetadataTombstone>,
  utxoLabels: Set<UtxoLabel> = emptySet(),
  labelAssignments: Set<UtxoLabelAssignment> = emptySet(),
  freezeStates: Set<UtxoFreezeState> = emptySet(),
): Instant? =
  (
    transactionNotes.map { it.updatedAt } +
      tombstones.map { it.deletedAt } +
      utxoLabels.map { it.updatedAt } +
      labelAssignments.map { it.updatedAt } +
      freezeStates.map { it.updatedAt }
  ).maxOrNull()

/**
 * Merges two snapshots of the same account into their union, resolving conflicts per record
 * with last-writer-wins. The merge is deterministic, commutative, associative and idempotent so
 * that devices and retries converge regardless of merge order:
 *
 * - Notes: newest `updatedAt` wins; a note tombstone wins when `deletedAt >= updatedAt`.
 * - Labels: newest `updatedAt` wins; a label tombstone always wins and also drops every
 *   assignment of that label.
 * - Label assignments: newest `updatedAt` wins per (outpoint, label); ties favor unassigned.
 * - Freeze states: newest `updatedAt` wins per outpoint; ties favor frozen.
 *
 * Exact ties between otherwise different records are broken by comparing their contents.
 */
fun mergeWalletMetadataSnapshots(
  first: WalletMetadataSnapshot?,
  second: WalletMetadataSnapshot?,
): WalletMetadataSnapshot? {
  val accountId = first?.accountId ?: second?.accountId ?: return null
  require(first == null || first.accountId == accountId) { "Snapshot account IDs must match." }
  require(second == null || second.accountId == accountId) { "Snapshot account IDs must match." }

  val allTombstones = first?.tombstones.orEmpty() + second?.tombstones.orEmpty()

  val notesByTransactionId = (first?.transactionNotes.orEmpty() + second?.transactionNotes.orEmpty())
    .groupBy { it.transactionId }
    .mapValues { (_, notes) -> notes.maxWith(noteComparator) }
  val noteTombstonesByTransactionId = allTombstones
    .filterIsInstance<WalletMetadataTombstone.DeletedTransactionNote>()
    .groupBy { it.transactionId }
    .mapValues { (_, tombstones) -> tombstones.maxBy { it.deletedAt } }

  val mergedNotes = notesByTransactionId.values
    .filter { note ->
      val tombstone = noteTombstonesByTransactionId[note.transactionId]
      tombstone == null || note.updatedAt > tombstone.deletedAt
    }
    .toSet()
  val mergedNoteTombstones = noteTombstonesByTransactionId.values
    .filter { tombstone ->
      val note = notesByTransactionId[tombstone.transactionId]
      note == null || tombstone.deletedAt >= note.updatedAt
    }
    .toSet()

  val mergedLabelTombstones = allTombstones
    .filterIsInstance<WalletMetadataTombstone.DeletedUtxoLabel>()
    .groupBy { it.labelId }
    .mapValues { (_, tombstones) -> tombstones.maxBy { it.deletedAt } }
  val mergedLabels = (first?.utxoLabels.orEmpty() + second?.utxoLabels.orEmpty())
    .filter { it.id !in mergedLabelTombstones }
    .groupBy { it.id }
    .map { (_, labels) -> labels.maxWith(labelComparator) }
    .toSet()
  val mergedAssignments =
    (first?.labelAssignments.orEmpty() + second?.labelAssignments.orEmpty())
      .filter { it.labelId !in mergedLabelTombstones }
      .groupBy { it.outPoint to it.labelId }
      .map { (_, assignments) -> assignments.maxWith(assignmentComparator) }
      .toSet()
  val mergedFreezeStates = (first?.freezeStates.orEmpty() + second?.freezeStates.orEmpty())
    .groupBy { it.outPoint }
    .map { (_, states) -> states.winningFreezeState() }
    .toSet()

  val mergedTombstones = mergedNoteTombstones + mergedLabelTombstones.values

  return WalletMetadataSnapshot(
    accountId = accountId,
    transactionNotes = mergedNotes,
    tombstones = mergedTombstones,
    utxoLabels = mergedLabels,
    labelAssignments = mergedAssignments,
    freezeStates = mergedFreezeStates,
    updatedAt = walletMetadataUpdatedAt(
      transactionNotes = mergedNotes,
      tombstones = mergedTombstones,
      utxoLabels = mergedLabels,
      labelAssignments = mergedAssignments,
      freezeStates = mergedFreezeStates
    ) ?: listOfNotNull(first?.updatedAt, second?.updatedAt).maxOrNull()
      ?: Instant.fromEpochMilliseconds(0)
  )
}

private val noteComparator = compareBy<TransactionNote>(
  { it.updatedAt },
  { it.note },
  { it.createdAt }
)

private val labelComparator = compareBy<UtxoLabel>(
  { it.updatedAt },
  { it.name },
  { it.inheritsToChange },
  { it.createdAt }
)

// On an exact tie, `!isAssigned` makes the unassigned record the max so removals win.
private val assignmentComparator = compareBy<UtxoLabelAssignment>(
  { it.updatedAt },
  { !it.isAssigned }
)

/**
 * Returns the state that wins among these states of one UTXO under the merge's last-writer-wins
 * rule: the newest, and on an exact tie the frozen one, because wrongly freezing a UTXO is safer
 * than wrongly spending it. The states must not be empty.
 */
fun Iterable<UtxoFreezeState>.winningFreezeState(): UtxoFreezeState = maxWith(freezeStateComparator)

/**
 * The frozen outpoints among these states, with txids in lowercase to match the wallet's coins.
 * Every spelling of an outpoint is resolved together with [winningFreezeState], so coin control
 * and spend enforcement agree on which coins are frozen.
 */
fun Iterable<UtxoFreezeState>.frozenOutPoints(): Set<WalletUtxoOutPoint> =
  groupBy { it.outPoint.withLowercaseTxid() }
    .filterValues { states -> states.winningFreezeState().isFrozen }
    .keys

private val freezeStateComparator = compareBy<UtxoFreezeState>(
  { it.updatedAt },
  { it.isFrozen }
)
