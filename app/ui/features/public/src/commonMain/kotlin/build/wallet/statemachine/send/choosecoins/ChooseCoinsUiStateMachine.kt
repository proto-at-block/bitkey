package build.wallet.statemachine.send.choosecoins

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine

/**
 * Lets the customer choose which coins (UTXOs) fund a send, opened from the "Coins in" row of the
 * send flow's coin step. Frozen coins are shown but can't be chosen. Pending coins can be chosen,
 * as automatic selection spends them too.
 * Only available while coin control is enabled.
 */
interface ChooseCoinsUiStateMachine : StateMachine<ChooseCoinsUiProps, ScreenModel>

/**
 * @property sendAmount the amount being sent, used to tell whether the chosen coins cover it.
 * @property feeRate the fee rate for the arrival time the customer picked. The screen estimates
 * the fee for the selected coins at this rate, so each added coin raises it. The customer can't
 * finish without one.
 * @property currentSelection the coins the transfer spends right now, whether the customer chose
 * them or automatic selection did. The screen opens with them selected. Coins that can't be
 * chosen are dropped.
 * @property insufficientSelection coins that were chosen before but turned out not to cover the
 * amount plus the fee once the transaction was built. The screen's fee is an estimate, so this
 * can happen for a selection right at the edge. While the selection matches these coins, the
 * screen says so and the customer can't finish.
 * @property onCoinsChosen called with the chosen coins when the customer is done.
 * @property onUseAutomatic called when the customer goes back to automatic coin selection.
 */
data class ChooseCoinsUiProps(
  val sendAmount: BitcoinTransactionSendAmount,
  val feeRate: FeeRate?,
  val currentSelection: Set<BdkOutPoint>,
  val insufficientSelection: Set<BdkOutPoint> = emptySet(),
  val onBack: () -> Unit,
  val onCoinsChosen: (Set<BdkOutPoint>) -> Unit,
  val onUseAutomatic: () -> Unit,
)
