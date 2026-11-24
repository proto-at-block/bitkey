package build.wallet.statemachine.coincontrol.list

import build.wallet.analytics.events.screen.id.EventTrackerScreenId

enum class CoinListEventTrackerScreenId : EventTrackerScreenId {
  /** Screen listing the wallet's coins on Available and Locked tabs */
  COIN_LIST,

  /** Loading screen shown while the coins load */
  COIN_LIST_LOADING,

  /** Error screen shown when the coins couldn't be loaded */
  COIN_LIST_LOAD_ERROR,
}
