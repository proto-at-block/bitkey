package build.wallet.availability

import kotlinx.datetime.Instant

/**
 * Grouping of the states of core features in the app, used to relay that information
 * to the customer in the case of limited functionality in the app
 */
data class FunctionalityFeatureStates(
  val send: FeatureState,
  val receive: FeatureState,
  val deposit: FeatureState,
  val sell: FeatureState,
  val customElectrumServer: FeatureState,
  val mobilePay: FeatureState,
  val securityAndRecovery: FeatureState,
  val deviceReplacement: FeatureState,
  val fiatExchangeRates: FeatureState,
  val notifications: FeatureState,
  val helpCenter: FeatureState,
  val cloudBackupHealth: FeatureState,
  val inheritance: FeatureState,
  val utxoConsolidation: FeatureState,
  val exportTools: FeatureState,
) {
  fun mostRestrictive(other: FunctionalityFeatureStates) =
    FunctionalityFeatureStates(
      send = send.mostRestrictive(other.send),
      receive = receive.mostRestrictive(other.receive),
      deposit = deposit.mostRestrictive(other.deposit),
      sell = sell.mostRestrictive(other.sell),
      customElectrumServer = customElectrumServer.mostRestrictive(other.customElectrumServer),
      mobilePay = mobilePay.mostRestrictive(other.mobilePay),
      securityAndRecovery = securityAndRecovery.mostRestrictive(other.securityAndRecovery),
      deviceReplacement = deviceReplacement.mostRestrictive(other.deviceReplacement),
      fiatExchangeRates = fiatExchangeRates.mostRestrictive(other.fiatExchangeRates),
      notifications = notifications.mostRestrictive(other.notifications),
      helpCenter = helpCenter.mostRestrictive(other.helpCenter),
      cloudBackupHealth = cloudBackupHealth.mostRestrictive(other.cloudBackupHealth),
      inheritance = inheritance.mostRestrictive(other.inheritance),
      utxoConsolidation = utxoConsolidation.mostRestrictive(other.utxoConsolidation),
      exportTools = exportTools.mostRestrictive(other.exportTools)
    )

  /**
   * The state a feature can be in.
   */
  sealed interface FeatureState {
    /**
     * The feature is fully available, show as enabled.
     */
    data object Available : FeatureState

    /**
     * The feature is unavailable to use, show as disabled.
     */
    data object Unavailable : FeatureState

    /**
     * The feature is out of date, show as disabled.
     */
    data class OutOfDate(val lastUpdated: Instant?) : FeatureState

    fun mostRestrictive(other: FeatureState): FeatureState =
      when {
        this is Unavailable || other is Unavailable -> Unavailable
        this is OutOfDate -> this
        else -> other
      }
  }
}
