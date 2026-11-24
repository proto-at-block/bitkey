package build.wallet.statemachine.coincontrol.detail

import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine

/**
 * Shows one coin (UTXO): its amount, address, when it was received and how many confirmations it
 * has. The customer can change its labels and lock or unlock it here. Locking takes effect right
 * away; unlocking asks the customer to confirm first.
 *
 * Only available while coin control is enabled. If the coin is spent while the screen is open,
 * the screen leaves.
 */
interface CoinDetailUiStateMachine : StateMachine<CoinDetailUiProps, ScreenModel>

/**
 * @property outPoint the coin to show.
 * @property onManageLabels opens label management from the label sheet, or `null` when the caller
 * can't open it yet. The sheet's "Edit" and "Add new" buttons only show when it's set.
 */
data class CoinDetailUiProps(
  val outPoint: WalletUtxoOutPoint,
  val onBack: () -> Unit,
  val onManageLabels: (() -> Unit)? = null,
)
