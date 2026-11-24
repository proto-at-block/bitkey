package build.wallet.recovery.sweep.history

import build.wallet.database.BitkeyDatabaseProvider
import build.wallet.database.sqldelight.RecoveryTransactionEntity
import build.wallet.db.DbError
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logFailure
import build.wallet.sqldelight.asFlowOfList
import build.wallet.sqldelight.awaitTransactionWithResult
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

@BitkeyInject(AppScope::class)
class RecoveryTransactionDaoImpl(
  private val databaseProvider: BitkeyDatabaseProvider,
) : RecoveryTransactionDao {
  override suspend fun save(transactions: List<RecoveryTransaction>): Result<Unit, DbError> =
    databaseProvider.database().recoveryTransactionQueries.awaitTransactionWithResult {
      transactions.forEach { tx ->
        insertTransaction(
          txid = tx.txid,
          sourceKeysetId = tx.sourceKeysetId,
          destinationKeysetId = tx.destinationKeysetId,
          amountSats = tx.amountSats.toLong(),
          feeSats = tx.feeSats.toLong(),
          broadcastAt = tx.broadcastAt,
          reason = tx.reason?.name
        )
      }
    }.logFailure { "Failed to save recovery transactions" }

  override fun transactions(): Flow<Result<List<RecoveryTransaction>, DbError>> =
    flow {
      emitAll(
        databaseProvider.database()
          .recoveryTransactionQueries
          .getTransactions()
          .asFlowOfList()
          .map { result ->
            result
              .map { entities -> entities.map { it.toRecoveryTransaction() } }
              .logFailure { "Failed to read recovery transactions" }
          }
          .distinctUntilChanged()
      )
    }

  private fun RecoveryTransactionEntity.toRecoveryTransaction() =
    RecoveryTransaction(
      txid = txid,
      sourceKeysetId = sourceKeysetId,
      destinationKeysetId = destinationKeysetId,
      amountSats = amountSats.toULong(),
      feeSats = feeSats.toULong(),
      broadcastAt = broadcastAt,
      reason = RecoveryTransactionReason.entries.find { it.name == reason }
    )
}
