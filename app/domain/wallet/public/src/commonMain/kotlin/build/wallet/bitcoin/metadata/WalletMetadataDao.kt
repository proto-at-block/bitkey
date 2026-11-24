package build.wallet.bitcoin.metadata

import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.db.DbError
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.Instant

@Suppress("TooManyFunctions")
interface WalletMetadataDao {
  suspend fun upsertTransactionNote(
    accountId: WalletMetadataAccountId,
    note: TransactionNote,
  ): Result<Unit, DbError>

  /**
   * Deletes the note for the given transaction and records a
   * [WalletMetadataTombstone.DeletedTransactionNote] so the deletion can be propagated
   * by future metadata sync/backup work.
   */
  suspend fun deleteTransactionNote(
    accountId: WalletMetadataAccountId,
    transactionId: BitcoinTransactionId,
    deletedAt: Instant,
  ): Result<Unit, DbError>

  /**
   * Emits all transaction notes for the given account, updating whenever notes
   * change in the database.
   */
  fun transactionNotes(
    accountId: WalletMetadataAccountId,
  ): Flow<Result<List<TransactionNote>, DbError>>

  suspend fun transactionNote(
    accountId: WalletMetadataAccountId,
    transactionId: BitcoinTransactionId,
  ): Result<TransactionNote?, DbError>

  /**
   * Emits the note for the given transaction (or `null` when none exists), updating
   * whenever the row changes in the database. Observes only the single row rather than
   * all notes for the account.
   */
  fun observeTransactionNote(
    accountId: WalletMetadataAccountId,
    transactionId: BitcoinTransactionId,
  ): Flow<Result<TransactionNote?, DbError>>

  suspend fun tombstones(
    accountId: WalletMetadataAccountId,
  ): Result<Set<WalletMetadataTombstone>, DbError>

  /**
   * Emits all UTXO labels for the given account, updating whenever labels change.
   */
  fun utxoLabels(
    accountId: WalletMetadataAccountId,
  ): Flow<Result<List<UtxoLabel>, DbError>>

  suspend fun utxoLabel(
    accountId: WalletMetadataAccountId,
    labelId: UtxoLabelId,
  ): Result<UtxoLabel?, DbError>

  /**
   * Creates or replaces a UTXO label. No-op if the label was previously deleted, since label ids
   * are never reused. Does not check [UtxoLabel.name] against other labels; local creates go
   * through [createUtxoLabel] instead.
   */
  suspend fun upsertUtxoLabel(
    accountId: WalletMetadataAccountId,
    label: UtxoLabel,
  ): Result<Unit, DbError>

  /**
   * Inserts a new UTXO label unless another label of the account already has its name, compared
   * ignoring case. Checks and inserts in one transaction so concurrent creates can't both succeed.
   */
  suspend fun createUtxoLabel(
    accountId: WalletMetadataAccountId,
    label: UtxoLabel,
  ): Result<CreateUtxoLabelResult, DbError>

  /**
   * Updates the name and [UtxoLabel.inheritsToChange] of [labelId], with the same transaction and
   * stamping guarantees as [setUtxoLabels]. Fails with [UpdateUtxoLabelResult.NameTaken] if [name]
   * differs from the label's current name ignoring case and another label already has it.
   */
  suspend fun updateUtxoLabel(
    accountId: WalletMetadataAccountId,
    labelId: UtxoLabelId,
    name: String,
    inheritsToChange: Boolean,
    now: Instant,
  ): Result<UpdateUtxoLabelResult, DbError>

  /**
   * Deletes a UTXO label along with every assignment of it, and records a
   * [WalletMetadataTombstone.DeletedUtxoLabel] so the deletion propagates through backups.
   */
  suspend fun deleteUtxoLabel(
    accountId: WalletMetadataAccountId,
    labelId: UtxoLabelId,
    deletedAt: Instant,
  ): Result<Unit, DbError>

  /**
   * Emits all label assignment registers for the given account, including unassigned ones.
   */
  fun labelAssignments(
    accountId: WalletMetadataAccountId,
  ): Flow<Result<List<UtxoLabelAssignment>, DbError>>

  /**
   * Writes label assignment registers in a single transaction. Assignments of deleted labels are
   * skipped. Callers pass at most one assignment per (outpoint, label).
   */
  suspend fun setLabelAssignments(
    accountId: WalletMetadataAccountId,
    assignments: Set<UtxoLabelAssignment>,
  ): Result<Unit, DbError>

  /**
   * Replaces the labels assigned to [outPoint] with [labelIds], recording removals as unassigned.
   * Reads and writes in one transaction so a concurrent snapshot merge can't interleave. Only
   * changed registers are written, stamped after the register they replace.
   */
  suspend fun setUtxoLabels(
    accountId: WalletMetadataAccountId,
    outPoint: WalletUtxoOutPoint,
    labelIds: Set<UtxoLabelId>,
    now: Instant,
  ): Result<SetUtxoLabelsResult, DbError>

  /**
   * Emits all freeze state registers for the given account, including unfrozen ones.
   */
  fun freezeStates(
    accountId: WalletMetadataAccountId,
  ): Flow<Result<List<UtxoFreezeState>, DbError>>

  /**
   * Writes freeze state registers in a single transaction. Callers pass at most one state per
   * outpoint.
   */
  suspend fun setFreezeStates(
    accountId: WalletMetadataAccountId,
    states: Set<UtxoFreezeState>,
  ): Result<Unit, DbError>

  /**
   * Sets the freeze state of [outPoints], with the same transaction and stamping guarantees as
   * [setUtxoLabels].
   *
   * @return whether any register was written.
   */
  suspend fun setUtxosFrozen(
    accountId: WalletMetadataAccountId,
    outPoints: Set<WalletUtxoOutPoint>,
    isFrozen: Boolean,
    now: Instant,
  ): Result<Boolean, DbError>

  suspend fun snapshot(
    accountId: WalletMetadataAccountId,
  ): Result<WalletMetadataSnapshot?, DbError>

  suspend fun mergeSnapshot(
    snapshot: WalletMetadataSnapshot,
  ): Result<WalletMetadataSnapshot, DbError>
}

sealed interface CreateUtxoLabelResult {
  data object Created : CreateUtxoLabelResult

  /** Another label, [existingLabelId], already has the name. Nothing was written. */
  data class NameTaken(val existingLabelId: UtxoLabelId) : CreateUtxoLabelResult
}

sealed interface UpdateUtxoLabelResult {
  /** [label] as stored after the update; [changed] is false if it already matched. */
  data class Applied(val label: UtxoLabel, val changed: Boolean) : UpdateUtxoLabelResult

  data object LabelNotFound : UpdateUtxoLabelResult

  /** Another label, [existingLabelId], already has the name. Nothing was written. */
  data class NameTaken(val existingLabelId: UtxoLabelId) : UpdateUtxoLabelResult
}

sealed interface SetUtxoLabelsResult {
  data class Applied(val changed: Boolean) : SetUtxoLabelsResult

  data class LabelNotFound(val labelId: UtxoLabelId) : SetUtxoLabelsResult
}
