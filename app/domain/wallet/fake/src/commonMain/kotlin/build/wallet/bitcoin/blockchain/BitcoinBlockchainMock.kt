package build.wallet.bitcoin.blockchain

import app.cash.turbine.Turbine
import app.cash.turbine.plusAssign
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkTransaction
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitcoin.transactions.BroadcastDetail
import build.wallet.bitcoin.transactions.Psbt
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.datetime.Clock

class BitcoinBlockchainMock(
  turbine: (String) -> Turbine<Any>,
  private val clock: Clock = Clock.System,
  private val defaultBlockHeight: Long = 807770,
  private val defaultBlockHash: String = "00000000000000000000cb4e25f60ca18a883d449b723771d8ebf4d4dae1f07e",
  private val defaultBroadcastDetail: BroadcastDetail =
    BroadcastDetail(
      broadcastTime = clock.now(),
      transactionId = "abcdef"
    ),
) : BitcoinBlockchain {
  val broadcastCalls = turbine("broadcast psbt calls")
  var broadcastResult: Result<BroadcastDetail, BdkError> = Ok(defaultBroadcastDetail)

  /** Runs during each broadcast, after it's recorded in [broadcastCalls]. */
  var onBroadcast: suspend () -> Unit = {}

  override suspend fun broadcast(psbt: Psbt): Result<BroadcastDetail, BdkError> {
    broadcastCalls += psbt
    onBroadcast()
    return broadcastResult
  }

  var latestBlockHeight: Result<Long, BdkError> = Ok(defaultBlockHeight)

  /** When set, [getLatestBlockHeight] waits for it to complete, like a slow server. */
  var latestBlockHeightGate: CompletableDeferred<Unit>? = null

  private val latestBlockHeightReadCountState = MutableStateFlow(0)

  /** How many [getLatestBlockHeight] calls have returned, so tests can wait for a read. */
  val latestBlockHeightReadCount: StateFlow<Int> = latestBlockHeightReadCountState

  override suspend fun getLatestBlockHeight(): Result<Long, BdkError> {
    latestBlockHeightGate?.await()
    return latestBlockHeight.also { latestBlockHeightReadCountState.update { it + 1 } }
  }

  var latestBlockHash: Result<String, BdkError> = Ok(defaultBlockHash)

  override suspend fun getLatestBlockHash(): Result<String, BdkError> {
    return latestBlockHash
  }

  override suspend fun getTx(txid: BitcoinTransactionId): Result<BdkTransaction?, BdkError> {
    error("No op")
  }

  fun reset() {
    latestBlockHeight = Ok(defaultBlockHeight)
    latestBlockHeightGate = null
    latestBlockHeightReadCountState.value = 0
    latestBlockHash = Ok(defaultBlockHash)
    broadcastResult = Ok(defaultBroadcastDetail)
    onBroadcast = {}
  }
}
