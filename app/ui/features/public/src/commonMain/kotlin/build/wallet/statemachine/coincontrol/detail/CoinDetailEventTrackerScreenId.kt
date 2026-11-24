package build.wallet.statemachine.coincontrol.detail

import build.wallet.analytics.events.screen.id.EventTrackerScreenId

enum class CoinDetailEventTrackerScreenId : EventTrackerScreenId {
  /** Screen showing one coin, where the customer can label, lock and unlock it */
  COIN_DETAIL,

  /** Loading screen shown while the coin loads */
  COIN_DETAIL_LOADING,

  /** Error screen shown when the coin couldn't be loaded */
  COIN_DETAIL_LOAD_ERROR,

  /** Sheet where the customer chooses which labels a coin has */
  COIN_DETAIL_LABELS,

  /** Sheet asking the customer to confirm unlocking a coin */
  COIN_DETAIL_UNLOCK,

  /** Error sheet shown when a coin's labels or lock couldn't be changed */
  COIN_DETAIL_UPDATE_ERROR,
}
