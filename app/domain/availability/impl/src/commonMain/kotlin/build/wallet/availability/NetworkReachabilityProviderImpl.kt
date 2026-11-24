package build.wallet.availability

import build.wallet.availability.NetworkConnection.ElectrumSyncerNetworkConnection
import build.wallet.availability.NetworkConnection.HttpClientNetworkConnection.F8e
import build.wallet.availability.NetworkReachability.REACHABLE
import build.wallet.availability.NetworkReachability.UNREACHABLE
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.F8eEnvironment
import build.wallet.platform.connectivity.InternetConnectionChecker
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.updateAndGet

@BitkeyInject(AppScope::class)
class NetworkReachabilityProviderImpl(
  private val f8eNetworkReachabilityService: F8eNetworkReachabilityService,
  private val internetConnectionChecker: InternetConnectionChecker,
  private val networkReachabilityEventDao: NetworkReachabilityEventDao,
) : NetworkReachabilityProvider {
  private val internetStatusMutableFlow = MutableStateFlow(REACHABLE)
  private val bitcoinNetworkStatusMutableFlow = MutableStateFlow(REACHABLE)
  private val consecutiveBitcoinNetworkFailures = MutableStateFlow(0)
  private val f8eStatusMutableFlowMap:
    MutableMap<F8eEnvironment, MutableStateFlow<NetworkReachability>> =
    mutableMapOf()

  /**
   * The last environment sent in [updateNetworkReachabilityForConnection] for
   * [NetworkConnection.HttpClientNetworkConnection.F8e].
   *
   * Stored in order to be able to update [f8eStatusMutableFlow] when other
   * connections send status updates.
   */
  private var f8eEnvironment: F8eEnvironment? = null

  override fun hasInternetConnection(): Boolean {
    return internetConnectionChecker.isConnected()
  }

  override fun internetReachabilityFlow(): StateFlow<NetworkReachability> =
    internetStatusMutableFlow

  override fun f8eReachabilityFlow(environment: F8eEnvironment): StateFlow<NetworkReachability> {
    return f8eStatusMutableFlow(environment)
  }

  override fun bitcoinNetworkReachabilityFlow(): StateFlow<NetworkReachability> =
    bitcoinNetworkStatusMutableFlow

  override suspend fun updateNetworkReachabilityForConnection(
    httpClient: HttpClient?,
    reachability: NetworkReachability,
    connection: NetworkConnection,
  ) {
    // Store the F8e environment
    if (connection is F8e) {
      f8eEnvironment = connection.environment
    }

    // Persist the event
    networkReachabilityEventDao.insertReachabilityEvent(connection, reachability)

    if (connection is ElectrumSyncerNetworkConnection) {
      updateBitcoinNetworkReachability(reachability)
    }

    // Update the flows based on the status
    when (reachability) {
      REACHABLE ->
        updateFlowsForReachableConnection(httpClient, connection)

      UNREACHABLE -> {
        updateFlowsForUnreachableConnection(httpClient, connection)
        // TODO (W-5711): Set up polling for re-connection
      }
    }
  }

  private suspend fun updateFlowsForReachableConnection(
    httpClient: HttpClient?,
    connection: NetworkConnection,
  ) {
    if (connection is F8e) {
      // If the connection is F8e and it is reporting REACHABLE, immediately update the flow.
      f8eStatusMutableFlow(connection.environment).emit(REACHABLE)
    } else if (httpClient != null) {
      // If the connection is not F8e and the status of F8e is UNREACHABLE, do a general F8e
      // connection check (not endpoint specific) and update the flow based on that.
      f8eEnvironment?.let { environment ->
        if (f8eStatusMutableFlow(environment).value == UNREACHABLE) {
          f8eNetworkReachabilityService.checkConnection(httpClient, environment)
            .onSuccess { f8eStatusMutableFlow(environment).emit(REACHABLE) }
        }
      }
    }
    // Update internet reachability only if platform-level connectivity agrees.
    // This prevents race conditions where background HTTP successes override a manually-set
    // unreachable state (important for testing), and handles edge cases where HTTP succeeds
    // but platform reports no connectivity (e.g., captive portal).
    if (internetConnectionChecker.isConnected()) {
      internetStatusMutableFlow.emit(REACHABLE)
    }
  }

  private suspend fun updateFlowsForUnreachableConnection(
    httpClient: HttpClient?,
    connection: NetworkConnection,
  ) {
    // Check platform-level network status FIRST to determine if this is a general internet issue
    // or an F8e-specific issue. This ordering ensures AppFunctionalityService sees InternetUnreachable
    // before F8eUnreachable when internet is down (important for correct cause attribution).
    if (!internetConnectionChecker.isConnected()) {
      // Internet is unreachable - set both flows to UNREACHABLE atomically
      internetStatusMutableFlow.emit(UNREACHABLE)
      // If internet is unreachable, F8e is also unreachable
      if (connection is F8e) {
        f8eStatusMutableFlow(connection.environment).emit(UNREACHABLE)
      }
      f8eEnvironment?.let { f8eStatusMutableFlow(it).emit(UNREACHABLE) }
      return
    }

    // Internet is reachable, so this is an F8e-specific issue
    internetStatusMutableFlow.emit(REACHABLE)

    // Update F8e flow if the connection is F8e
    if (connection is F8e && httpClient != null) {
      // First perform a general F8e connection check (not endpoint specific) to double-check that
      // there's not an isolated incident with the specific endpoint that experienced a failure,
      // and update the reachability based on that check
      f8eNetworkReachabilityService.checkConnection(httpClient, connection.environment)
        .onSuccess { f8eStatusMutableFlow(connection.environment).emit(REACHABLE) }
        .onFailure { f8eStatusMutableFlow(connection.environment).emit(UNREACHABLE) }
    } else if (connection is F8e) {
      // This case should only be hit if the connection is F8e and the httpClient is null due to the
      // use of the ForceOfflinePlugin. In this case, we can't check the connection, so we just
      // update the flow to UNREACHABLE.
      f8eStatusMutableFlow(connection.environment).emit(UNREACHABLE)
    }
  }

  private fun updateBitcoinNetworkReachability(reachability: NetworkReachability) {
    // Failures while offline are explained by being offline, so they don't count.
    if (reachability == REACHABLE || !internetConnectionChecker.isConnected()) {
      consecutiveBitcoinNetworkFailures.value = 0
      bitcoinNetworkStatusMutableFlow.value = REACHABLE
    } else if (consecutiveBitcoinNetworkFailures.updateAndGet { it + 1 } >= FAILURES_BEFORE_UNREACHABLE) {
      bitcoinNetworkStatusMutableFlow.value = UNREACHABLE
    }
  }

  private fun f8eStatusMutableFlow(
    environment: F8eEnvironment,
  ): MutableStateFlow<NetworkReachability> {
    return f8eStatusMutableFlowMap.getOrPut(environment) { MutableStateFlow(REACHABLE) }
  }
}

private const val FAILURES_BEFORE_UNREACHABLE = 2
