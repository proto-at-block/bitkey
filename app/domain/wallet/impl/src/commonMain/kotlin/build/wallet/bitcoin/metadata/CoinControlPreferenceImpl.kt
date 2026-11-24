package build.wallet.bitcoin.metadata

import build.wallet.catchingResult
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logFailure
import build.wallet.store.KeyValueStoreFactory
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOr
import com.github.michaelbull.result.mapError
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@BitkeyInject(AppScope::class)
class CoinControlPreferenceImpl(
  private val keyValueStoreFactory: KeyValueStoreFactory,
) : CoinControlPreference {
  private val lock = Mutex()

  /** The stored value, or `null` until it's been read. */
  private val enabled = MutableStateFlow<Boolean?>(null)

  override fun isEnabled(): Flow<Boolean> =
    flow {
      if (enabled.value == null) load()
      emitAll(enabled.filterNotNull())
    }.distinctUntilChanged()

  override suspend fun set(enabled: Boolean): Result<Unit, Error> =
    lock.withLock {
      catchingResult { keyValueStoreFactory.getOrCreate(STORE_NAME).putBoolean(KEY, enabled) }
        .onSuccess { this.enabled.value = enabled }
        .logFailure { "Could not save the coin control preference" }
        .mapError { Error("Could not save the coin control preference", it) }
    }

  override suspend fun clear(): Result<Unit, Error> =
    lock.withLock {
      catchingResult { keyValueStoreFactory.getOrCreate(STORE_NAME).remove(KEY) }
        .onSuccess { enabled.value = false }
        .mapError { Error("Could not clear the coin control preference", it) }
    }

  private suspend fun load() {
    lock.withLock {
      if (enabled.value != null) return
      enabled.value =
        catchingResult { keyValueStoreFactory.getOrCreate(STORE_NAME).getBoolean(KEY, false) }
          .logFailure { "Could not read the coin control preference; treating it as off" }
          .getOr(false)
    }
  }

  private companion object {
    const val STORE_NAME = "CoinControlPreferenceStore"

    /**
     * Prefixed because on iOS every store shares the app's standard UserDefaults.
     */
    const val KEY = "coin-control.enabled"
  }
}
