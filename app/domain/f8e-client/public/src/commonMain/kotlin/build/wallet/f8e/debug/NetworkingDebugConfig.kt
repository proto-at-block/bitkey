package build.wallet.f8e.debug

data class NetworkingDebugConfig(
  /**
   * If `true`, all f8e http requests will fail. This option is helpful for testing app behavior
   * when Block is down. Requests are intercepted and failed by [FailF8eRequestsPlugin].
   */
  val failF8eRequests: Boolean,
  /**
   * If `true`, every Electrum connection fails, to test an unreachable Bitcoin network.
   */
  val failElectrumConnections: Boolean = false,
) {
  companion object
}
