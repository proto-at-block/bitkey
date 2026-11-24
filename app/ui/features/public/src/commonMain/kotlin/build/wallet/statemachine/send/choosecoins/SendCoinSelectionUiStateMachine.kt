package build.wallet.statemachine.send.choosecoins

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.bitkey.account.FullAccount
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine
import kotlinx.collections.immutable.ImmutableMap

/**
 * Lets the customer change which coins a send spends, from the "Coins in" row of the send flow's
 * coin step ([SelectCoinsUiStateMachine]). Shows [ChooseCoinsUiStateMachine], then rebuilds the send's fees, and its PSBTs in
 * the pre-built PSBT flow, for the new selection.
 *
 * The choose-coins screen estimates the fee from transaction sizes. If the real build can't fund
 * the selected arrival time with the chosen coins, the customer goes back to the choose-coins
 * screen, which says the coins don't cover it.
 */
interface SendCoinSelectionUiStateMachine : StateMachine<SendCoinSelectionUiProps, ScreenModel>

/**
 * @property selectedPriority the arrival time the customer picked. The choose-coins screen
 * estimates the fee at its rate, and the chosen coins must fund it.
 * @property selectedOutPoints the coins the customer chose earlier, or empty under automatic
 * selection.
 * @property currentInputs the coins the transaction spends right now. Under automatic selection,
 * these are the coins BDK picked. The choose-coins screen opens with them selected.
 * @property usePreBuiltPsbts whether the send uses pre-built PSBTs
 * (`PreBuiltPsbtFlowFeatureFlag`). If so, the PSBTs are rebuilt for the new selection. If not,
 * only the fees are, and the confirmation builds its PSBTs from them.
 * @property preBuiltInputs the coins any of the send's pre-built PSBTs spend, across every arrival
 * time, or empty outside the pre-built PSBT flow. A faster option can spend a coin the others
 * don't, and confirmation reuses these PSBTs as built, so locking any of them rebuilds the send.
 * @property onBack called when the customer leaves without changing the selection. If a coin the
 * send spends was locked meanwhile, or under automatic selection a coin was unlocked, the send is
 * rebuilt and [onSelectionChanged] is called instead. If every coin the customer chose was
 * locked, the choose-coins screen shows again with none chosen, so the send doesn't switch to
 * automatic selection on its own.
 * @property onExit called when the customer leaves the coin step altogether: Back on the
 * choose-coins screen after every coin they chose was locked, when there's no selection to go
 * back to. The caller discards the send's selection and PSBTs.
 * @property onSelectionChanged called with the new selection (empty for automatic), the fee for
 * each arrival time it can fund, and the rebuilt PSBTs in the pre-built PSBT flow. The fees always
 * include [selectedPriority].
 */
data class SendCoinSelectionUiProps(
  val account: FullAccount,
  val recipientAddress: BitcoinAddress,
  val sendAmount: BitcoinTransactionSendAmount,
  val selectedPriority: EstimatedTransactionPriority,
  val selectedOutPoints: Set<BdkOutPoint>,
  val currentInputs: Set<BdkOutPoint>,
  val usePreBuiltPsbts: Boolean,
  val preBuiltInputs: Set<BdkOutPoint>,
  val onBack: () -> Unit,
  val onExit: () -> Unit,
  val onSelectionChanged: (
    selectedOutPoints: Set<BdkOutPoint>,
    fees: ImmutableMap<EstimatedTransactionPriority, Fee>,
    preBuiltPsbts: PsbtsForSendAmount?,
  ) -> Unit,
)
