package build.wallet.recovery.sweep.history

import build.wallet.db.DbError
import build.wallet.db.DbTransactionError
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

class RecoveryTransactionDaoFake : RecoveryTransactionDao {
  private val saved = MutableStateFlow<List<RecoveryTransaction>>(emptyList())

  val transactions: List<RecoveryTransaction> get() = saved.value

  /** How many times [save] was called, including saves that changed nothing. */
  val saveCalls = MutableStateFlow(0)

  /** How many saves fail, saving nothing, before saves succeed again. */
  var failingSaves = 0

  override suspend fun save(transactions: List<RecoveryTransaction>): Result<Unit, DbError> {
    saveCalls.value++
    if (failingSaves > 0) {
      failingSaves--
      return Err(DbTransactionError(cause = Error("Failed to save")))
    }
    val savedTxids = saved.value.map { it.txid }.toMutableSet()
    saved.value += transactions.filter { savedTxids.add(it.txid) }
    return Ok(Unit)
  }

  override fun transactions(): Flow<Result<List<RecoveryTransaction>, DbError>> =
    saved.map { transactions -> Ok(transactions.sortedWith(compareBy({ it.broadcastAt }, { it.txid.value }))) }

  fun reset() {
    saved.value = emptyList()
    saveCalls.value = 0
    failingSaves = 0
  }
}
