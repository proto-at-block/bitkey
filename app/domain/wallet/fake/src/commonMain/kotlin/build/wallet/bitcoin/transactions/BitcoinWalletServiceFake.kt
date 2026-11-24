package build.wallet.bitcoin.transactions

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitcoin.wallet.WalletInitialSyncStatus
import build.wallet.bitcoin.wallet.WalletInitialSyncStatus.NotRequired
import build.wallet.time.someInstant
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onSuccess
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

class BitcoinWalletServiceFake : BitcoinWalletService {
  private val defaultBroadcastTransactionId: (Psbt) -> String = { it.id }

  val transactionsData = MutableStateFlow<TransactionsData?>(null)
  val initialSyncStatus = MutableStateFlow<WalletInitialSyncStatus>(NotRequired)
  var syncCalls = 0
  var spendingWallet = MutableStateFlow<SpendingWallet?>(null)
  var syncResult: Result<Unit, Error> = Ok(Unit)

  override fun spendingWallet() = spendingWallet

  override suspend fun sync(): Result<Unit, Error> {
    syncCalls += 1
    return syncResult.onSuccess {
      spendingWallet.value?.sync()
    }
  }

  override suspend fun syncWithWideLookahead(): Result<Unit, Error> {
    syncCalls += 1
    return syncResult.onSuccess {
      spendingWallet.value?.syncWithWideLookahead()
    }
  }

  override fun transactionsData() = transactionsData

  override fun initialSyncStatus() = initialSyncStatus

  fun setTransactions(transactions: List<BitcoinTransaction>) {
    transactionsData.update {
      (it ?: TransactionsDataMock).copy(
        transactions = transactions.toImmutableList()
      )
    }
  }

  val broadcastedPsbts = MutableStateFlow<List<Psbt>>(emptyList())
  var broadcastError: Error? = null

  /** Answers each broadcast: an error fails it, and null falls back to [broadcastError]. */
  var onBroadcast: ((Psbt) -> Error?)? = null
  var broadcastTransactionId: (Psbt) -> String = defaultBroadcastTransactionId

  override suspend fun broadcast(
    psbt: Psbt,
    estimatedTransactionPriority: EstimatedTransactionPriority,
  ): Result<BroadcastDetail, Error> {
    broadcastedPsbts.update { it + psbt }
    val error = onBroadcast?.let { it(psbt) } ?: broadcastError
    return error?.let { Err(it) } ?: Ok(
      BroadcastDetail(
        broadcastTime = someInstant,
        transactionId = broadcastTransactionId(psbt)
      )
    )
  }

  var createPsbtsForSendAmountResult: Result<PsbtsForSendAmount, Error>? = null

  /** The selection passed to the latest [createPsbtsForSendAmount] call, or `null` before one. */
  var latestCreatePsbtsSelectedOutPoints: Set<BdkOutPoint>? = null

  override suspend fun createPsbtsForSendAmount(
    sendAmount: BitcoinTransactionSendAmount,
    recipientAddress: BitcoinAddress,
    selectedOutPoints: Set<BdkOutPoint>,
  ): Result<PsbtsForSendAmount, Error> {
    latestCreatePsbtsSelectedOutPoints = selectedOutPoints
    return createPsbtsForSendAmountResult ?: Ok(
      PsbtsForSendAmount(
        fastest = PsbtMock,
        thirtyMinutes = PsbtMock,
        sixtyMinutes = PsbtMock
      )
    )
  }

  fun reset() {
    transactionsData.value = null
    initialSyncStatus.value = NotRequired
    syncCalls = 0
    broadcastError = null
    onBroadcast = null
    broadcastTransactionId = defaultBroadcastTransactionId
    broadcastedPsbts.value = emptyList()
    spendingWallet.value = null
    syncResult = Ok(Unit)
    createPsbtsForSendAmountResult = null
    latestCreatePsbtsSelectedOutPoints = null
  }
}
