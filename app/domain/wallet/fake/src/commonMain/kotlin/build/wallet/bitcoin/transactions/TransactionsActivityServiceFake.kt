package build.wallet.bitcoin.transactions

import build.wallet.activity.Transaction
import build.wallet.activity.TransactionsActivityService
import build.wallet.activity.TransactionsActivityState
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

class TransactionsActivityServiceFake : TransactionsActivityService {
  var wideLookaheadSyncCalls = 0

  override suspend fun sync(): Result<Unit, Error> = Ok(Unit)

  override suspend fun syncWithWideLookahead(): Result<Unit, Error> {
    wideLookaheadSyncCalls += 1
    return Ok(Unit)
  }

  private val _transactionsState = MutableStateFlow<TransactionsActivityState>(
    TransactionsActivityState.InitialLoading
  )
  override val transactionsState: MutableStateFlow<TransactionsActivityState> = _transactionsState

  override val activeAndInactiveWalletTransactions = MutableStateFlow<List<Transaction>?>(null)

  override val inactiveKeysetTransactions =
    MutableStateFlow<Map<String, List<BitcoinTransaction>>?>(null)

  override fun transactionById(transactionId: String): Flow<Transaction?> {
    return transactionsState.map { state ->
      (state as? TransactionsActivityState.Loaded)
        ?.transactions
        ?.find { it.id == transactionId }
    }
  }

  fun setTransactions(transactions: List<Transaction>) {
    transactionsState.value = when {
      transactions.isEmpty() -> TransactionsActivityState.Empty
      else -> TransactionsActivityState.Loaded(transactions)
    }
    activeAndInactiveWalletTransactions.value = transactions
  }

  fun reset() {
    wideLookaheadSyncCalls = 0
    activeAndInactiveWalletTransactions.value = null
    inactiveKeysetTransactions.value = null
    _transactionsState.value = TransactionsActivityState.InitialLoading
  }
}
