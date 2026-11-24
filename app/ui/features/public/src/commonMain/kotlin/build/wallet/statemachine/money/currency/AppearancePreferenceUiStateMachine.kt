package build.wallet.statemachine.money.currency

import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine

interface AppearancePreferenceUiStateMachine : StateMachine<AppearancePreferenceProps, ScreenModel>

/**
 * @param onBack: Callback for toolbar back button. If null, no back button is shown.
 * @param hasMoneyMovementActions: Whether the account's Home screen shows money movement actions
 * (Buy, Sell, Send, Receive). Lite accounts don't, so their Home preview omits the actions and the
 * Buy/Sell visibility toggles are hidden.
 */
data class AppearancePreferenceProps(
  val onBack: () -> Unit,
  val hasMoneyMovementActions: Boolean = true,
)
