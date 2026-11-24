package build.wallet.statemachine.coincontrol.labels

import build.wallet.analytics.events.screen.id.EventTrackerScreenId

enum class CoinLabelsEventTrackerScreenId : EventTrackerScreenId {
  /** Screen listing the customer's coin labels */
  COIN_LABELS,

  /** Loading screen shown while the customer's coin labels load */
  COIN_LABELS_LOADING,

  /** Error screen shown when the customer's coin labels couldn't be loaded */
  COIN_LABELS_LOAD_ERROR,

  /** Sheet for naming a new coin label */
  COIN_LABEL_ADD,

  /** Sheet for renaming or deleting a coin label */
  COIN_LABEL_EDIT,

  /** Sheet asking the customer to confirm deleting a coin label */
  COIN_LABEL_DELETE_CONFIRMATION,
}
