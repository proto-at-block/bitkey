package build.wallet.statemachine.coincontrol.management

import build.wallet.bitkey.account.FullAccount
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine

/**
 * The Settings screen for managing UTXOs: it starts consolidation, turns coin control on and off,
 * and, while coin control is on, opens the coin list.
 *
 * Coin control can't be turned off while coins are locked. Instead, the customer is asked to
 * unlock every coin, which turns coin control off once they're all unlocked.
 *
 * Only available while the coin control feature flag is on. Without it, Settings opens
 * consolidation directly.
 */
interface UtxoManagementUiStateMachine : StateMachine<UtxoManagementUiProps, ScreenModel>

/**
 * @property onConsolidationSuccess called when a consolidation started here finishes.
 * @property onShowLabels opens label management from the Labels row.
 */
data class UtxoManagementUiProps(
  val account: FullAccount,
  val onBack: () -> Unit,
  val onConsolidationSuccess: () -> Unit,
  val onShowLabels: () -> Unit,
)
