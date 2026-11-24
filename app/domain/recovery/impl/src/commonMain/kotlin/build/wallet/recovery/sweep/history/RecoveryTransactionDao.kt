package build.wallet.recovery.sweep.history

import build.wallet.db.DbError
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow

/**
 * Saves the [RecoveryTransaction]s recoveries broadcast. Rows are never deleted.
 */
interface RecoveryTransactionDao {
  /**
   * Saves [transactions] in one write. A transaction already saved keeps its row, so the time a
   * recovery broadcast it wins over one rebuilt from the chain.
   */
  suspend fun save(transactions: List<RecoveryTransaction>): Result<Unit, DbError>

  /** Every saved transaction, oldest first. */
  fun transactions(): Flow<Result<List<RecoveryTransaction>, DbError>>
}
