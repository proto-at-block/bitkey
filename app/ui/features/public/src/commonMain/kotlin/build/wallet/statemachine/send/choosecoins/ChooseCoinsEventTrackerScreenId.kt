package build.wallet.statemachine.send.choosecoins

import build.wallet.analytics.events.screen.id.EventTrackerScreenId

enum class ChooseCoinsEventTrackerScreenId : EventTrackerScreenId {
  /** Send flow step showing the coins a send spends and the change it creates */
  SEND_SELECT_COINS,

  /** Loading screen shown while the send flow's coin step works out the coins a send spends */
  SEND_SELECT_COINS_LOADING,

  /** Screen where the customer chooses which coins fund a send */
  SEND_CHOOSE_COINS,

  /** Loading screen shown while the wallet's coins load */
  SEND_CHOOSE_COINS_LOADING,

  /** Error screen shown when the wallet's coins couldn't be loaded */
  SEND_CHOOSE_COINS_LOAD_ERROR,

  /** Loading screen shown while a transfer is rebuilt for the chosen coins */
  SEND_CHOOSE_COINS_UPDATING_TRANSACTION,
}
