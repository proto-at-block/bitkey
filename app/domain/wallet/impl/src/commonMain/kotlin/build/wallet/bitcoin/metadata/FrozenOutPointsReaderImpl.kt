@file:OptIn(ExperimentalCoroutinesApi::class)

package build.wallet.bitcoin.metadata

import build.wallet.account.AccountService
import build.wallet.account.AccountStatus.ActiveAccount
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.logging.logWarn
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.map
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformWhile
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@BitkeyInject(AppScope::class)
class FrozenOutPointsReaderImpl(
  private val accountService: AccountService,
  private val walletMetadataDao: WalletMetadataDao,
  private val coinControlFeatureFlag: CoinControlFeatureFlag,
) : FrozenOutPointsReader {
  override fun frozenOutPointsUpdates(): Flow<Result<Set<BdkOutPoint>, Error>> =
    coinControlFeatureFlag.flagValue()
      .map { it.isEnabled() }
      .distinctUntilChanged()
      .flatMapLatest { coinControlEnabled ->
        // Freezes only take effect with coin control on. Otherwise spends behave as if none existed.
        // This checks the flag rather than CoinControlGate on purpose. The gate is on whenever a
        // coin is locked, so with the flag on it can only be off when there's nothing to enforce.
        // And the gate reads unreadable locks as none, where this has to fail closed.
        if (coinControlEnabled) activeAccountFrozenOutPoints() else flowOf(Ok(emptySet()))
      }

  private fun activeAccountFrozenOutPoints(): Flow<Result<Set<BdkOutPoint>, Error>> =
    // Read the status rather than activeAccount(), which reports a failed lookup as no account
    // and so would let every frozen coin be spent.
    accountService.accountStatus().flatMapLatest { statusResult ->
      when {
        statusResult.isErr -> flowOf(Err(statusResult.error))
        else -> when (val status = statusResult.value) {
          is ActiveAccount ->
            walletMetadataDao
              .freezeStates(WalletMetadataAccountId.fromAccountId(status.account.accountId))
              .map { result -> result.map { it.toFrozenOutPoints() } }
          else -> flowOf(Ok(emptySet()))
        }
      }
    }
      // Neither a failed account lookup nor a failed freeze-state query recovers in place: the
      // query's flow ends after a failure, and flatMapLatest won't restart it while the account
      // stays the same; the account status combines several queries and keeps reporting the
      // failed one's error while the others stay live. So start both reads again after an error.
      .resubscribingAfterFailures()

  private fun List<UtxoFreezeState>.toFrozenOutPoints(): Set<BdkOutPoint> {
    // Resolved the same way as coin control's view, so what it shows as frozen is what's
    // enforced here.
    val frozen = frozenOutPoints()
      .map { it.toBdkOutPoint() }
      .toSet()

    // A restored or corrupted backup can hold txids that aren't valid. They can't match any of
    // the wallet's coins, so they have no effect, but the lock the customer set is lost.
    val malformedCount = frozen.count { !it.txid.isTxidHex() }
    if (malformedCount > 0) {
      logWarn { "Ignoring $malformedCount frozen outpoints with malformed txids" }
    }
    return frozen
  }
}

private const val TXID_HEX_LENGTH = 64

private val INITIAL_RETRY_DELAY = 1.seconds
private val MAX_RETRY_DELAY = 5.minutes

/**
 * Stops reading after a failed read and reads again after a backoff, so freeze changes are seen
 * again once reads recover, whether or not the failed read's flow ever completes. Reports a thrown
 * failure, such as the database failing to open, as an [Err], so one-shot reads fail closed through
 * their [Result]. The backoff resets after a successful read.
 */
private fun <T> Flow<Result<T, Error>>.resubscribingAfterFailures(): Flow<Result<T, Error>> =
  flow {
    var retryDelay = INITIAL_RETRY_DELAY
    while (true) {
      var failed = false
      this@resubscribingAfterFailures
        .catch { cause -> emit(Err(Error("Unable to read freeze states", cause))) }
        // Stop collecting at the first error, which also cancels any reads still live upstream.
        .transformWhile { result ->
          failed = result.isErr
          if (!failed) retryDelay = INITIAL_RETRY_DELAY
          emit(result)
          !failed
        }
        .collect { emit(it) }
      if (!failed) return@flow
      delay(retryDelay)
      retryDelay = minOf(retryDelay * 2, MAX_RETRY_DELAY)
    }
  }

private fun String.isTxidHex(): Boolean = length == TXID_HEX_LENGTH && all { it in '0'..'9' || it in 'a'..'f' }
