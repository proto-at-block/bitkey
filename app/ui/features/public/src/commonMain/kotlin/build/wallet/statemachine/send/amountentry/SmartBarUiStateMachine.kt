package build.wallet.statemachine.send.amountentry

import androidx.compose.runtime.Immutable
import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.StateMachine
import build.wallet.statemachine.send.TransferAmountUiState

/**
 * Renders contextual information beneath the amount on the transfer screen — currently a
 * tappable "Send Max" hint when the entered amount meets or exceeds the available balance.
 */
data class SmartBarModel(
  val title: LabelModel.StringWithStyledSubstringModel,
  val onClick: () -> Unit,
)

interface SmartBarUiStateMachine : StateMachine<SmartBarUiProps, SmartBarModel?>

/**
 * @property hasLockedCoins whether some of the wallet's coins are locked, so Send Max sends only
 * the unlocked balance.
 */
@Immutable
data class SmartBarUiProps(
  val transferAmountState: TransferAmountUiState,
  val hasLockedCoins: Boolean = false,
  val onSendMaxClick: () -> Unit,
)
