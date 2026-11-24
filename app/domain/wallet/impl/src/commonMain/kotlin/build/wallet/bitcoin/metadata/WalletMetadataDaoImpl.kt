package build.wallet.bitcoin.metadata

import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.catchingResult
import build.wallet.database.BitkeyDatabaseProvider
import build.wallet.database.sqldelight.WalletMetadataQueries
import build.wallet.database.sqldelight.WalletMetadataTransactionNoteEntity
import build.wallet.database.sqldelight.WalletMetadataTransactionNoteTombstoneEntity
import build.wallet.database.sqldelight.WalletMetadataUtxoFreezeStateEntity
import build.wallet.database.sqldelight.WalletMetadataUtxoLabelAssignmentEntity
import build.wallet.database.sqldelight.WalletMetadataUtxoLabelEntity
import build.wallet.database.sqldelight.WalletMetadataUtxoLabelTombstoneEntity
import build.wallet.db.DbError
import build.wallet.db.DbQueryError
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.sqldelight.asFlowOfList
import build.wallet.sqldelight.asFlowOfOneOrNull
import build.wallet.sqldelight.awaitAsOneOrNullResult
import build.wallet.sqldelight.awaitTransactionWithResult
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.andThen
import com.github.michaelbull.result.mapError
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.milliseconds

@BitkeyInject(AppScope::class)
class WalletMetadataDaoImpl(
  private val databaseProvider: BitkeyDatabaseProvider,
) : WalletMetadataDao {
  override suspend fun upsertTransactionNote(
    accountId: WalletMetadataAccountId,
    note: TransactionNote,
  ): Result<Unit, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        deleteTransactionNoteTombstone(accountId, note.transactionId)
        upsertTransactionNote(
          accountId = accountId,
          transactionId = note.transactionId,
          note = note.note,
          createdAt = note.createdAt,
          updatedAt = note.updatedAt
        )
      }

  override suspend fun deleteTransactionNote(
    accountId: WalletMetadataAccountId,
    transactionId: BitcoinTransactionId,
    deletedAt: Instant,
  ): Result<Unit, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        deleteTransactionNote(accountId, transactionId)
        upsertDeletedTransactionNote(accountId, transactionId, deletedAt)
      }

  override fun transactionNotes(
    accountId: WalletMetadataAccountId,
  ): Flow<Result<List<TransactionNote>, DbError>> =
    flow {
      emitAll(
        databaseProvider.database()
          .walletMetadataQueries
          .selectTransactionNotesForAccount(accountId)
          .asFlowOfList()
          .map { result ->
            result.andThen { entities ->
              // Validate persisted rows inside the Result boundary: a corrupt row
              // surfaces as a DbError instead of throwing.
              catchingResult { entities.map { it.toTransactionNote() } }
                .mapError { DbQueryError(cause = it) }
            }
          }
      )
    }

  override fun observeTransactionNote(
    accountId: WalletMetadataAccountId,
    transactionId: BitcoinTransactionId,
  ): Flow<Result<TransactionNote?, DbError>> =
    flow {
      emitAll(
        databaseProvider.database()
          .walletMetadataQueries
          .selectTransactionNote(accountId, transactionId)
          .asFlowOfOneOrNull()
          .map { result ->
            result.andThen { entity ->
              // Validate the persisted row inside the Result boundary: a corrupt row
              // surfaces as a DbError instead of throwing.
              catchingResult { entity?.toTransactionNote() }
                .mapError { DbQueryError(cause = it) }
            }
          }
      )
    }

  override suspend fun transactionNote(
    accountId: WalletMetadataAccountId,
    transactionId: BitcoinTransactionId,
  ): Result<TransactionNote?, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .selectTransactionNote(accountId, transactionId)
      .awaitAsOneOrNullResult()
      .andThen { entity ->
        catchingResult { entity?.toTransactionNote() }
          .mapError { DbQueryError(cause = it) }
      }

  override suspend fun tombstones(
    accountId: WalletMetadataAccountId,
  ): Result<Set<WalletMetadataTombstone>, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        val noteTombstones = selectDeletedTransactionNotesForAccount(accountId)
          .executeAsList()
          .map { note -> note.toTombstone() }
        val labelTombstones = selectDeletedUtxoLabelsForAccount(accountId)
          .executeAsList()
          .map { label -> label.toTombstone() }
        noteTombstones.toSet() + labelTombstones
      }

  override fun utxoLabels(
    accountId: WalletMetadataAccountId,
  ): Flow<Result<List<UtxoLabel>, DbError>> =
    flow {
      emitAll(
        databaseProvider.database()
          .walletMetadataQueries
          .selectUtxoLabelsForAccount(accountId)
          .asFlowOfList()
          .map { result ->
            result.andThen { entities ->
              catchingResult { entities.map { it.toUtxoLabel() } }
                .mapError { DbQueryError(cause = it) }
            }
          }
      )
    }

  override suspend fun utxoLabel(
    accountId: WalletMetadataAccountId,
    labelId: UtxoLabelId,
  ): Result<UtxoLabel?, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .selectUtxoLabel(accountId, labelId)
      .awaitAsOneOrNullResult()
      .andThen { entity ->
        catchingResult { entity?.toUtxoLabel() }
          .mapError { DbQueryError(cause = it) }
      }

  override suspend fun upsertUtxoLabel(
    accountId: WalletMetadataAccountId,
    label: UtxoLabel,
  ): Result<Unit, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        if (selectDeletedUtxoLabel(accountId, label.id).executeAsOneOrNull() == null) {
          upsertUtxoLabel(accountId, label)
        }
      }

  override suspend fun createUtxoLabel(
    accountId: WalletMetadataAccountId,
    label: UtxoLabel,
  ): Result<CreateUtxoLabelResult, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        when (val existingLabelId = labelWithName(accountId, label.name, excluding = null)) {
          null -> {
            if (selectDeletedUtxoLabel(accountId, label.id).executeAsOneOrNull() == null) {
              upsertUtxoLabel(accountId, label)
            }
            CreateUtxoLabelResult.Created
          }
          else -> CreateUtxoLabelResult.NameTaken(existingLabelId)
        }
      }

  override suspend fun updateUtxoLabel(
    accountId: WalletMetadataAccountId,
    labelId: UtxoLabelId,
    name: String,
    inheritsToChange: Boolean,
    now: Instant,
  ): Result<UpdateUtxoLabelResult, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        val existing = selectUtxoLabel(accountId, labelId).executeAsOneOrNull()?.toUtxoLabel()
        // Only a real rename can collide. Keeping the name, or changing only its case, stays
        // allowed even if a label merged in by sync already shares it.
        val nameTakenBy = existing
          ?.takeUnless { label -> label.name.equals(name, ignoreCase = true) }
          ?.let { labelWithName(accountId, name, excluding = labelId) }
        when {
          existing == null -> UpdateUtxoLabelResult.LabelNotFound
          nameTakenBy != null -> UpdateUtxoLabelResult.NameTaken(nameTakenBy)
          existing.name == name && existing.inheritsToChange == inheritsToChange ->
            UpdateUtxoLabelResult.Applied(existing, changed = false)
          else -> {
            val label = existing.copy(
              name = name,
              inheritsToChange = inheritsToChange,
              updatedAt = nextWalletMetadataUpdatedAt(now = now, previous = existing.updatedAt)
            )
            upsertUtxoLabel(accountId, label)
            UpdateUtxoLabelResult.Applied(label, changed = true)
          }
        }
      }

  override suspend fun deleteUtxoLabel(
    accountId: WalletMetadataAccountId,
    labelId: UtxoLabelId,
    deletedAt: Instant,
  ): Result<Unit, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        deleteUtxoLabel(accountId, labelId)
        deleteUtxoLabelAssignmentsForLabel(accountId, labelId)
        upsertDeletedUtxoLabel(accountId, labelId, deletedAt)
      }

  override fun labelAssignments(
    accountId: WalletMetadataAccountId,
  ): Flow<Result<List<UtxoLabelAssignment>, DbError>> =
    flow {
      emitAll(
        databaseProvider.database()
          .walletMetadataQueries
          .selectUtxoLabelAssignmentsForAccount(accountId)
          .asFlowOfList()
          .map { result ->
            result.andThen { entities ->
              catchingResult { entities.map { it.toAssignment() } }
                .mapError { DbQueryError(cause = it) }
            }
          }
      )
    }

  override suspend fun setLabelAssignments(
    accountId: WalletMetadataAccountId,
    assignments: Set<UtxoLabelAssignment>,
  ): Result<Unit, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        val deletedLabelIds = selectDeletedUtxoLabelsForAccount(accountId)
          .executeAsList()
          .map { label -> label.labelId }
          .toSet()
        assignments
          .filter { assignment -> assignment.labelId !in deletedLabelIds }
          .forEach { assignment -> upsertUtxoLabelAssignment(accountId, assignment) }
      }

  override suspend fun setUtxoLabels(
    accountId: WalletMetadataAccountId,
    outPoint: WalletUtxoOutPoint,
    labelIds: Set<UtxoLabelId>,
    now: Instant,
  ): Result<SetUtxoLabelsResult, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        val missingLabelId = labelIds.firstOrNull { labelId ->
          selectUtxoLabel(accountId, labelId).executeAsOneOrNull() == null
        }
        when (missingLabelId) {
          null -> {
            val existing = selectUtxoLabelAssignmentsForOutPoint(
              accountId = accountId,
              txid = outPoint.txid,
              vout = outPoint.vout.toLong()
            ).executeAsList()
              .map { entity -> entity.toAssignment() }
              .associateBy { assignment -> assignment.labelId }
            val changes = (labelIds + existing.keys).mapNotNull { labelId ->
              val current = existing[labelId]
              val isAssigned = labelId in labelIds
              registerUpdatedAt(current?.isAssigned, current?.updatedAt, isAssigned, now)
                ?.let { updatedAt -> UtxoLabelAssignment(outPoint, labelId, isAssigned, updatedAt) }
            }
            changes.forEach { assignment -> upsertUtxoLabelAssignment(accountId, assignment) }
            SetUtxoLabelsResult.Applied(changed = changes.isNotEmpty())
          }
          else -> SetUtxoLabelsResult.LabelNotFound(missingLabelId)
        }
      }

  override fun freezeStates(
    accountId: WalletMetadataAccountId,
  ): Flow<Result<List<UtxoFreezeState>, DbError>> =
    flow {
      emitAll(
        databaseProvider.database()
          .walletMetadataQueries
          .selectUtxoFreezeStatesForAccount(accountId)
          .asFlowOfList()
          .map { result ->
            result.andThen { entities ->
              catchingResult { entities.map { it.toFreezeState() } }
                .mapError { DbQueryError(cause = it) }
            }
          }
      )
    }

  override suspend fun setFreezeStates(
    accountId: WalletMetadataAccountId,
    states: Set<UtxoFreezeState>,
  ): Result<Unit, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        states.forEach { state -> upsertUtxoFreezeState(accountId, state) }
      }

  override suspend fun setUtxosFrozen(
    accountId: WalletMetadataAccountId,
    outPoints: Set<WalletUtxoOutPoint>,
    isFrozen: Boolean,
    now: Instant,
  ): Result<Boolean, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        // A restored backup can hold an outpoint under another txid spelling, which
        // FrozenOutPointsReader treats as the same coin. Resolve each outpoint across its stored
        // spellings with the merge rule, and write every spelling so that they agree. An edit is
        // only a no-op once every row agrees and, for a freeze, the requested spelling is stored.
        val storedBySpelling = selectUtxoFreezeStatesForAccount(accountId)
          .executeAsList()
          .map { entity -> entity.toFreezeState() }
          .groupBy { state -> state.outPoint.withLowercaseTxid() }
        val changes = outPoints.flatMap { outPoint ->
          val stored = storedBySpelling[outPoint.withLowercaseTxid()].orEmpty()
          // Missing registers read as unfrozen, so unfreezing an outpoint with no rows is a no-op.
          val alreadyApplied = stored.all { state -> state.isFrozen == isFrozen } &&
            (!isFrozen || stored.any { state -> state.outPoint == outPoint })
          if (alreadyApplied) return@flatMap emptyList()
          val current = stored.takeIf { states -> states.isNotEmpty() }?.winningFreezeState()
          val updatedAt = nextWalletMetadataUpdatedAt(now = now, previous = current?.updatedAt)
          (stored.map { state -> state.outPoint } + outPoint)
            .distinct()
            .map { spelling -> UtxoFreezeState(spelling, isFrozen, updatedAt) }
        }
        changes.forEach { state -> upsertUtxoFreezeState(accountId, state) }
        changes.isNotEmpty()
      }

  override suspend fun snapshot(
    accountId: WalletMetadataAccountId,
  ): Result<WalletMetadataSnapshot?, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult { readSnapshot(accountId) }

  override suspend fun mergeSnapshot(
    snapshot: WalletMetadataSnapshot,
  ): Result<WalletMetadataSnapshot, DbError> =
    databaseProvider.database()
      .walletMetadataQueries
      .awaitTransactionWithResult {
        // Read, merge, clear, and rewrite inside a single transaction so a concurrent local edit
        // cannot land between the read and the rewrite and be silently deleted.
        val accountId = snapshot.accountId
        val existing = readSnapshot(accountId)
        val merged = mergeWalletMetadataSnapshots(existing, snapshot) ?: snapshot

        clearTransactionNotesForAccount(accountId)
        clearTransactionNoteTombstonesForAccount(accountId)
        clearUtxoLabelsForAccount(accountId)
        clearUtxoLabelTombstonesForAccount(accountId)
        clearUtxoLabelAssignmentsForAccount(accountId)
        clearUtxoFreezeStatesForAccount(accountId)

        merged.transactionNotes.forEach { note ->
          upsertTransactionNote(
            accountId = accountId,
            transactionId = note.transactionId,
            note = note.note,
            createdAt = note.createdAt,
            updatedAt = note.updatedAt
          )
        }
        merged.tombstones.forEach { tombstone ->
          when (tombstone) {
            is WalletMetadataTombstone.DeletedTransactionNote ->
              upsertDeletedTransactionNote(
                accountId = accountId,
                transactionId = tombstone.transactionId,
                deletedAt = tombstone.deletedAt
              )
            is WalletMetadataTombstone.DeletedUtxoLabel ->
              upsertDeletedUtxoLabel(
                accountId = accountId,
                labelId = tombstone.labelId,
                deletedAt = tombstone.deletedAt
              )
          }
        }
        merged.utxoLabels.forEach { label -> upsertUtxoLabel(accountId, label) }
        merged.labelAssignments.forEach { assignment ->
          upsertUtxoLabelAssignment(accountId, assignment)
        }
        merged.freezeStates.forEach { state -> upsertUtxoFreezeState(accountId, state) }
        merged
      }
}

/**
 * Reads all metadata for [accountId], or `null` when the account has none. Must be called
 * inside a transaction so the tables are read consistently.
 */
private fun WalletMetadataQueries.readSnapshot(
  accountId: WalletMetadataAccountId,
): WalletMetadataSnapshot? {
  val notes = selectTransactionNotesForAccount(accountId)
    .executeAsList()
    .map { it.toTransactionNote() }
    .toSet()
  val tombstones = selectDeletedTransactionNotesForAccount(accountId)
    .executeAsList()
    .map { it.toTombstone() }
    .toSet() +
    selectDeletedUtxoLabelsForAccount(accountId)
      .executeAsList()
      .map { it.toTombstone() }
      .toSet()
  val labels = selectUtxoLabelsForAccount(accountId)
    .executeAsList()
    .map { it.toUtxoLabel() }
    .toSet()
  val assignments = selectUtxoLabelAssignmentsForAccount(accountId)
    .executeAsList()
    .map { it.toAssignment() }
    .toSet()
  val freezeStates = selectUtxoFreezeStatesForAccount(accountId)
    .executeAsList()
    .map { it.toFreezeState() }
    .toSet()

  if (listOf(notes, tombstones, labels, assignments, freezeStates).all { it.isEmpty() }) {
    return null
  }
  return WalletMetadataSnapshot(
    accountId = accountId,
    transactionNotes = notes,
    tombstones = tombstones,
    utxoLabels = labels,
    labelAssignments = assignments,
    freezeStates = freezeStates
  )
}

/**
 * The id of the first label of [accountId], in creation order, other than [excluding] whose name
 * matches [name] ignoring case, or `null` if there is none. Must be called inside a transaction so
 * a concurrent create can't land between this check and the write that depends on it.
 *
 * Compares the stored columns without building a [UtxoLabel], so one corrupt row can't block
 * every create and rename. A corrupt name (blank, untrimmed or too long) never equals a
 * normalized one anyway.
 *
 * Only guards local creates and renames. Snapshot merges from sync and backup restore keep
 * duplicate names, since merges resolve labels by id and must never fail over a name.
 */
private fun WalletMetadataQueries.labelWithName(
  accountId: WalletMetadataAccountId,
  name: String,
  excluding: UtxoLabelId?,
): UtxoLabelId? =
  selectUtxoLabelsForAccount(accountId)
    .executeAsList()
    .filter { it.labelId != excluding && it.name.equals(name, ignoreCase = true) }
    .minWithOrNull(compareBy({ it.createdAt }, { it.labelId.value }))
    ?.labelId

/**
 * Stamp for setting a boolean register to [value], or `null` when it already holds [value].
 * Missing registers read as `false`, so no-op edits don't write or trigger a backup.
 */
private fun registerUpdatedAt(
  current: Boolean?,
  currentUpdatedAt: Instant?,
  value: Boolean,
  now: Instant,
): Instant? =
  when ((current ?: false) == value) {
    true -> null
    false -> nextWalletMetadataUpdatedAt(now = now, previous = currentUpdatedAt)
  }

/**
 * Timestamp for a local edit replacing a record last written at [previous]. Merges are
 * last-writer-wins, so always stamp after the record being replaced. Otherwise an edit from a
 * device with a lagging clock gets reverted on the next sync.
 */
private fun nextWalletMetadataUpdatedAt(
  now: Instant,
  previous: Instant?,
): Instant =
  when (previous) {
    null -> now
    else -> maxOf(now, previous + 1.milliseconds)
  }

private fun WalletMetadataQueries.upsertUtxoLabel(
  accountId: WalletMetadataAccountId,
  label: UtxoLabel,
) = upsertUtxoLabel(
  accountId = accountId,
  labelId = label.id,
  name = label.name,
  inheritsToChange = label.inheritsToChange,
  createdAt = label.createdAt,
  updatedAt = label.updatedAt
)

private fun WalletMetadataQueries.upsertUtxoLabelAssignment(
  accountId: WalletMetadataAccountId,
  assignment: UtxoLabelAssignment,
) = upsertUtxoLabelAssignment(
  accountId = accountId,
  txid = assignment.outPoint.txid,
  vout = assignment.outPoint.vout.toLong(),
  labelId = assignment.labelId,
  isAssigned = assignment.isAssigned,
  updatedAt = assignment.updatedAt
)

private fun WalletMetadataQueries.upsertUtxoFreezeState(
  accountId: WalletMetadataAccountId,
  state: UtxoFreezeState,
) = upsertUtxoFreezeState(
  accountId = accountId,
  txid = state.outPoint.txid,
  vout = state.outPoint.vout.toLong(),
  isFrozen = state.isFrozen,
  updatedAt = state.updatedAt
)

private fun WalletMetadataTransactionNoteEntity.toTransactionNote(): TransactionNote =
  TransactionNote(
    transactionId = transactionId,
    note = note,
    createdAt = createdAt,
    updatedAt = updatedAt
  )

private fun WalletMetadataTransactionNoteTombstoneEntity.toTombstone():
  WalletMetadataTombstone.DeletedTransactionNote =
  WalletMetadataTombstone.DeletedTransactionNote(
    transactionId = transactionId,
    deletedAt = deletedAt
  )

private fun WalletMetadataUtxoLabelEntity.toUtxoLabel(): UtxoLabel =
  UtxoLabel(
    id = labelId,
    name = name,
    inheritsToChange = inheritsToChange,
    createdAt = createdAt,
    updatedAt = updatedAt
  )

private fun WalletMetadataUtxoLabelTombstoneEntity.toTombstone():
  WalletMetadataTombstone.DeletedUtxoLabel =
  WalletMetadataTombstone.DeletedUtxoLabel(
    labelId = labelId,
    deletedAt = deletedAt
  )

private fun WalletMetadataUtxoLabelAssignmentEntity.toAssignment(): UtxoLabelAssignment =
  UtxoLabelAssignment(
    outPoint = WalletUtxoOutPoint(txid = txid, vout = vout.toVout()),
    labelId = labelId,
    isAssigned = isAssigned,
    updatedAt = updatedAt
  )

private fun WalletMetadataUtxoFreezeStateEntity.toFreezeState(): UtxoFreezeState =
  UtxoFreezeState(
    outPoint = WalletUtxoOutPoint(txid = txid, vout = vout.toVout()),
    isFrozen = isFrozen,
    updatedAt = updatedAt
  )

private fun Long.toVout(): UInt {
  require(this in 0..UInt.MAX_VALUE.toLong()) { "Stored UTXO vout $this is out of range." }
  return toUInt()
}
