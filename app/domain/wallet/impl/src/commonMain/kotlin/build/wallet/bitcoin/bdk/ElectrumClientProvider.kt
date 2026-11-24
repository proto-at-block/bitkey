package build.wallet.bitcoin.bdk

import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.debug.NetworkingDebugService
import build.wallet.platform.app.AppSessionManager
import build.wallet.platform.app.AppSessionState.BACKGROUND
import kotlinx.atomicfu.locks.ReentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import uniffi.bdk.ElectrumClient

@BitkeyInject(AppScope::class)
class ElectrumClientProviderImpl(
  appCoroutineScope: CoroutineScope,
  appSessionManager: AppSessionManager,
  private val networkingDebugService: NetworkingDebugService,
) : ElectrumClientProvider {
  private val cacheLock = ReentrantLock()
  private var cachedElectrumClient: ElectrumClient? = null
  private var cachedElectrumUrl: String? = null

  init {
    appSessionManager.appSessionState
      .onEach { sessionState ->
        if (sessionState == BACKGROUND) {
          clearCache()
        }
      }
      .launchIn(appCoroutineScope)
  }

  override fun <T> withClient(
    url: String,
    block: (ElectrumClient) -> T,
  ): T {
    if (networkingDebugService.config.value.failElectrumConnections) {
      throw ElectrumConnectionsDisabledException()
    }
    return cacheLock.withLock {
      val client = getOrCreateLocked(url)
      block(client)
    }
  }

  override fun invalidate(url: String) {
    cacheLock.withLock {
      if (cachedElectrumUrl == url) {
        clearCacheLocked()
      }
    }
  }

  private fun clearCache() {
    cacheLock.withLock {
      clearCacheLocked()
    }
  }

  private fun clearCacheLocked() {
    cachedElectrumClient?.close()
    cachedElectrumClient = null
    cachedElectrumUrl = null
  }

  private fun getOrCreateLocked(url: String): ElectrumClient {
    val cachedClient = cachedElectrumClient
    if (cachedClient != null && cachedElectrumUrl == url) {
      return cachedClient
    }

    cachedElectrumClient?.close()
    val client = ElectrumClient(
      url = url,
      socks5 = null,
      timeoutSecs = SOCKET_TIMEOUT_SECS,
      retry = RETRY_COUNT,
      validateDomain = true
    )
    cachedElectrumClient = client
    cachedElectrumUrl = url
    return client
  }

  private companion object {
    /**
     * Per-read/write socket timeout. Without one, electrum_client uses the OS default (no
     * timeout), so a stalled server or half-open TCP connection blocks the sync, and every later
     * sync that queues behind [cacheLock], indefinitely.
     *
     * The timeout applies to each socket read, not to a whole scan, so a 1000-stop-gap full scan
     * with 100-script batches still completes as long as each batch response arrives in time.
     * Slightly longer than legacy BDK's 5s to leave headroom for large batch responses.
     */
    const val SOCKET_TIMEOUT_SECS: UByte = 10u

    /** Attempts per request before giving up. Matches legacy BDK's retry count. */
    const val RETRY_COUNT: UByte = 5u
  }
}
