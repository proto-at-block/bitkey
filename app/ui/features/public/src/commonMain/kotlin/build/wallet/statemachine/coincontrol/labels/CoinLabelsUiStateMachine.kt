package build.wallet.statemachine.coincontrol.labels

import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine

/**
 * Lets the customer list, add, rename and delete their coin labels. Customers create every
 * label themselves. Deleting a label removes it from every coin.
 *
 * An edit toggle switches between the plain list and edit mode, where tapping a label opens it
 * to rename or delete it, so a row never has two tap targets.
 *
 * Only available while coin control is enabled.
 */
interface CoinLabelsUiStateMachine : StateMachine<CoinLabelsUiProps, ScreenModel>

data class CoinLabelsUiProps(
  val onBack: () -> Unit,
)
