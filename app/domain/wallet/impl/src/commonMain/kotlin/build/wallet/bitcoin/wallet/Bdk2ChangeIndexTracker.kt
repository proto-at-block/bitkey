package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.BdkIO
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.catchingResult
import build.wallet.logging.LogLevel.Warn
import build.wallet.logging.logFailure
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.mapError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.Instant
import uniffi.bdk.KeychainKind
import uniffi.bdk.Persister
import uniffi.bdk.UnconfirmedTx
import uniffi.bdk.Psbt as BdkV2Psbt
import uniffi.bdk.Wallet as BdkV2Wallet

/**
 * Decides which change (internal) indices a BDK2 wallet's PSBT builds may use.
 *
 * Building a PSBT with change reveals the next change index and marks it used, so every build
 * would move on to a fresh index even though most PSBTs are never broadcast: fee estimates, the
 * send flow's per-priority PSBTs, of which at most one is broadcast, and abandoned speed-ups.
 * Unused indices would pile up until the app restarts, and a run of 20 or more hides later change
 * from watch-only wallets that import our descriptor with a typical gap limit. So builds give their
 * index back ([release]), and a PSBT that's about to be published takes it again ([reserve]).
 *
 * One instance per [SpendingWalletV2Impl], sharing its [bdkWallet].
 */
internal class Bdk2ChangeIndexTracker(
  private val walletIdentifier: String,
  private val bdkWallet: BdkV2Wallet,
  private val persister: Persister,
  private val reservedChangeDao: Bdk2ReservedChangeDao,
) {
  private val restoreMutex = Mutex()

  /** Whether the reservations [reserve] stored have been reapplied to [bdkWallet]. */
  private var restored = false

  /**
   * Change indices reserved since this instance was created, which [release] must leave used.
   * Only read and written on [Dispatchers.BdkIO], which runs on a single thread.
   */
  private val reservedIndices = mutableSetOf<UInt>()

  /**
   * Lets the next build reuse the change index [bdkPsbt] took. Call this on [Dispatchers.BdkIO].
   *
   * The index stays revealed, so incremental syncs still watch it. An index that [reserve] or
   * [restore] reserved stays used: a sibling PSBT with the same change may be being published
   * while this one was built. BDK also ignores this for indices that already have an indexed
   * output.
   */
  fun release(bdkPsbt: BdkV2Psbt) {
    catchingResult {
      bdkPsbt.changeIndices()
        .filterNot { it in reservedIndices }
        .forEach { index -> bdkWallet.unmarkUsed(KeychainKind.INTERNAL, index) }
    }.logFailure(logLevel = Warn) { "BDK2 change index release failed" }
  }

  /**
   * Marks [psbt]'s change indices used, so that later builds pay change elsewhere.
   *
   * Call this before the request that publishes [psbt] goes out: if the response is lost, the
   * transaction may be published without the app knowing. BDK keeps the mark only in memory, so
   * the index is also stored in [reservedChangeDao] and reapplied after a restart (see
   * [restore]). A transaction that's never published costs one change index.
   */
  suspend fun reserve(psbt: Psbt): Result<Unit, Error> =
    withContext(Dispatchers.BdkIO) {
      coroutineBinding {
        val indices = catchingResult {
          BdkV2Psbt(psbt.base64).changeIndices().onEach { index ->
            reservedIndices += index
            bdkWallet.markUsed(KeychainKind.INTERNAL, index)
          }
        }.bind()
        val highest = indices.maxOrNull() ?: return@coroutineBinding
        reservedChangeDao.recordReservedChangeIndex(walletIdentifier, highest).bind()
      }.mapError { SpendingWalletV2Error.ReserveChangeFailed(it) }
    }

  /**
   * Reapplies the reservations [reserve] stored, once per instance. Call this before every PSBT
   * build: without it, a build right after a restart could reuse the change address of a
   * transaction whose broadcast response was lost, before a sync finds that transaction.
   *
   * If this fails, the build goes ahead and the next build tries again.
   */
  suspend fun restore() {
    if (restored) return
    restoreMutex.withLock {
      if (restored) return
      coroutineBinding {
        val highest = reservedChangeDao.highestReservedChangeIndex(walletIdentifier).bind()
        if (highest != null) {
          withContext(Dispatchers.BdkIO) {
            catchingResult {
              bdkWallet.listUnusedAddresses(KeychainKind.INTERNAL)
                .filter { it.index <= highest }
                .forEach {
                  reservedIndices += it.index
                  bdkWallet.markUsed(KeychainKind.INTERNAL, it.index)
                }
            }
          }.bind()
        }
        restored = true
      }.logFailure(logLevel = Warn) { "Failed to restore reserved BDK2 change" }
    }
  }

  /**
   * Adds a just-published transaction to the wallet's local state, as a sync that saw it in the
   * mempool would.
   *
   * Until the wallet knows about the published transaction, a reservation that was lost, or a
   * build from other inputs, could pay change to the same address. Applying it here marks that
   * change used, and its inputs spent, without waiting on a sync. Transactions that spend none of
   * this wallet's coins, such as a sweep from another keyset, are left to sync.
   */
  suspend fun recordBroadcast(
    psbt: Psbt,
    broadcastTime: Instant,
  ): Result<Unit, Error> =
    withContext(Dispatchers.BdkIO) {
      catchingResult {
        val tx = BdkV2Psbt(psbt.base64).extractTx()
        if (bdkWallet.sentAndReceived(tx).sent.toSat() > 0uL) {
          bdkWallet.applyUnconfirmedTxs(
            listOf(UnconfirmedTx(tx = tx, lastSeen = broadcastTime.epochSeconds.toULong()))
          )
          bdkWallet.persist(persister)
        }
        Unit
      }.mapError { SpendingWalletV2Error.RecordBroadcastTransactionFailed(it) }
    }

  /**
   * The change (internal) indices [this] PSBT pays to. Receive addresses are left out: one paid
   * by a self-send may have been handed out by getLastUnusedAddress, which marks it used so it
   * isn't handed out again.
   */
  private fun BdkV2Psbt.changeIndices(): List<UInt> =
    extractTx().output().mapNotNull { output ->
      bdkWallet.derivationOfSpk(output.scriptPubkey)
        ?.takeIf { it.keychain == KeychainKind.INTERNAL }
        ?.index
    }
}
