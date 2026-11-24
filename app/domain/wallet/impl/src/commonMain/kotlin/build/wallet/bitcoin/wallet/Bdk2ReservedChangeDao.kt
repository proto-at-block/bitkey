package build.wallet.bitcoin.wallet

import build.wallet.catchingResult
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.store.KeyValueStoreFactory
import com.github.michaelbull.result.Result
import com.russhwolf.settings.coroutines.SuspendSettings

/**
 * Remembers which BDK2 change indices were reserved for a transaction being published, so they
 * stay reserved after the app restarts.
 *
 * BDK only keeps an index marked used in memory, and a transaction whose broadcast response was
 * lost isn't known to the wallet until a sync finds it. Storing the highest reserved index is
 * enough: builds pay change to the lowest unused index, so every lower index was already used or
 * reserved when it was picked.
 */
interface Bdk2ReservedChangeDao {
  /** The highest change index reserved for [walletIdentifier], or null if there is none. */
  suspend fun highestReservedChangeIndex(walletIdentifier: String): Result<UInt?, Throwable>

  /** Records that [index] was reserved, keeping the highest index recorded so far. */
  suspend fun recordReservedChangeIndex(
    walletIdentifier: String,
    index: UInt,
  ): Result<Unit, Throwable>
}

@BitkeyInject(AppScope::class)
class Bdk2ReservedChangeDaoImpl(
  private val keyValueStoreFactory: KeyValueStoreFactory,
) : Bdk2ReservedChangeDao {
  override suspend fun highestReservedChangeIndex(
    walletIdentifier: String,
  ): Result<UInt?, Throwable> =
    catchingResult {
      store().getLongOrNull(highestIndexKey(walletIdentifier))?.toUInt()
    }

  override suspend fun recordReservedChangeIndex(
    walletIdentifier: String,
    index: UInt,
  ): Result<Unit, Throwable> =
    catchingResult {
      val store = store()
      val key = highestIndexKey(walletIdentifier)
      val highest = store.getLongOrNull(key)
      if (highest == null || index.toLong() > highest) {
        store.putLong(key, index.toLong())
      }
    }

  private suspend fun store(): SuspendSettings =
    keyValueStoreFactory.getOrCreate(STORE_NAME)

  private fun highestIndexKey(walletIdentifier: String): String =
    "${KEY_PREFIX}highest-index-$walletIdentifier"

  private companion object {
    const val STORE_NAME = "Bdk2ReservedChange"

    /** On iOS all stores share the app's standard UserDefaults, so keys carry this prefix. */
    const val KEY_PREFIX = "bdk2-reserved-change."
  }
}
