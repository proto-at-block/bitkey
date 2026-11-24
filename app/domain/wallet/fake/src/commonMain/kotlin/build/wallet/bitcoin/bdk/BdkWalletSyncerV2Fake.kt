package build.wallet.bitcoin.bdk

import app.cash.turbine.Turbine
import build.wallet.bdk.bindings.BdkError
import build.wallet.bitcoin.BitcoinNetworkType
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.delay
import uniffi.bdk.Persister
import uniffi.bdk.Wallet
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

class BdkWalletSyncerV2Fake(
  turbine: (String) -> Turbine<Any>,
) : BdkWalletSyncerV2 {
  val syncCalls = turbine("sync bdk v2 wallet calls")

  /**
   * The `forceFullScan` argument of each call to [sync], in call order.
   */
  val forceFullScanArgs = mutableListOf<Boolean>()

  /**
   * The `lookahead` argument of each call to [sync], in call order.
   */
  val lookaheadArgs = mutableListOf<UInt>()

  var syncDelay: Duration = ZERO
  var syncResult: Result<Unit, BdkError> = Ok(Unit)
  var onSync: suspend (Wallet) -> Unit = {}

  override suspend fun sync(
    bdkWallet: Wallet,
    persister: Persister,
    networkType: BitcoinNetworkType,
    forceFullScan: Boolean,
    lookahead: UInt,
  ): Result<Unit, BdkError> {
    syncCalls.add(bdkWallet)
    forceFullScanArgs.add(forceFullScan)
    lookaheadArgs.add(lookahead)
    delay(syncDelay)
    if (syncResult.isOk) {
      onSync(bdkWallet)
    }
    return syncResult
  }

  fun reset() {
    forceFullScanArgs.clear()
    lookaheadArgs.clear()
    syncDelay = ZERO
    syncResult = Ok(Unit)
    onSync = {}
  }
}
