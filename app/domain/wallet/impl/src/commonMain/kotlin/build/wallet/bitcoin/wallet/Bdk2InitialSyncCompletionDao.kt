package build.wallet.bitcoin.wallet

import build.wallet.catchingResult
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.store.KeyValueStoreFactory
import com.github.michaelbull.result.Result
import com.russhwolf.settings.coroutines.SuspendSettings

/**
 * Tracks which BDK2 wallets have completed an initial full scan.
 *
 * A wallet without a marker must full scan before its data is trusted, even if its BDK2 database
 * already has a checkpoint. The database may be stale: it could have been created during an earlier
 * BDK2 session, after which legacy BDK used new addresses that BDK2 never revealed.
 */
interface Bdk2InitialSyncCompletionDao {
  suspend fun isComplete(walletIdentifier: String): Result<Boolean, Throwable>

  suspend fun markComplete(walletIdentifier: String): Result<Unit, Throwable>

  /**
   * Clears one wallet's marker so it full scans on its next sync, for example after its BDK2
   * database was recreated.
   */
  suspend fun invalidate(walletIdentifier: String): Result<Unit, Throwable>

  /**
   * Clears every wallet's marker so each BDK2 wallet full scans again on its next sync.
   *
   * Call this whenever legacy BDK is in use, since BDK2 databases stop tracking new activity then.
   */
  suspend fun invalidateAll(): Result<Unit, Throwable>
}

@BitkeyInject(AppScope::class)
class Bdk2InitialSyncCompletionDaoImpl(
  private val keyValueStoreFactory: KeyValueStoreFactory,
) : Bdk2InitialSyncCompletionDao {
  override suspend fun isComplete(walletIdentifier: String): Result<Boolean, Throwable> =
    catchingResult {
      store().getInt(fullScanVersionKey(walletIdentifier), defaultValue = 0) >= FULL_SCAN_VERSION
    }

  override suspend fun markComplete(walletIdentifier: String): Result<Unit, Throwable> =
    catchingResult {
      store().putInt(fullScanVersionKey(walletIdentifier), FULL_SCAN_VERSION)
    }

  override suspend fun invalidate(walletIdentifier: String): Result<Unit, Throwable> =
    catchingResult {
      store().remove(fullScanVersionKey(walletIdentifier))
    }

  override suspend fun invalidateAll(): Result<Unit, Throwable> =
    catchingResult {
      // Not clear(): on iOS every store shares the app's standard UserDefaults.
      val store = store()
      store.keys().filter { it.startsWith(KEY_PREFIX) }.forEach { store.remove(it) }
    }

  private suspend fun store(): SuspendSettings =
    keyValueStoreFactory.getOrCreate(STORE_NAME)

  private fun fullScanVersionKey(walletIdentifier: String): String =
    "${KEY_PREFIX}full-scan-version-$walletIdentifier"

  private companion object {
    const val STORE_NAME = "Bdk2InitialSyncCompletion"

    /**
     * Prefixes every key this DAO writes. On iOS all stores share the app's standard UserDefaults,
     * so this is what keeps [invalidateAll] to BDK2's own keys.
     */
    const val KEY_PREFIX = "bdk2-initial-sync."

    /**
     * Bump to make every BDK2 wallet full scan again on its next sync.
     *
     * Version 1 replaced the unversioned `completed-` markers, which could be written by a sync
     * that only refreshed a stale database's previously revealed addresses.
     *
     * Version 2 came with the incremental sync lookahead. Before it, an install only re-checked
     * addresses it had revealed itself, so one more full scan picks up payments made in the
     * meantime to addresses revealed elsewhere (legacy BDK, a restored-from phone, another device).
     */
    const val FULL_SCAN_VERSION = 2
  }
}
