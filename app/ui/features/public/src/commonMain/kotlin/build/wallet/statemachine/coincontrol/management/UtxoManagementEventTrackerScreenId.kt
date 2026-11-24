package build.wallet.statemachine.coincontrol.management

import build.wallet.analytics.events.screen.id.EventTrackerScreenId

enum class UtxoManagementEventTrackerScreenId : EventTrackerScreenId {
  /** Settings screen for consolidation and coin control */
  UTXO_MANAGEMENT,

  /** Loading screen shown while the coin control setting loads */
  UTXO_MANAGEMENT_LOADING,

  /** Sheet shown when the customer turns coin control off while coins are locked */
  UTXO_MANAGEMENT_DISABLE_WITH_LOCKED_COINS,

  /** Error sheet shown when coin control couldn't be turned on or off, or coins unlocked */
  UTXO_MANAGEMENT_UPDATE_ERROR,
}
