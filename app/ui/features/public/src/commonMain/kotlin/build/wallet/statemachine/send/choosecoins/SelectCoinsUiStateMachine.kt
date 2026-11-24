package build.wallet.statemachine.send.choosecoins

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.bitkey.account.FullAccount
import build.wallet.money.exchange.ExchangeRate
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine
import kotlinx.collections.immutable.ImmutableList

/**
 * The send flow's coin control step, between amount entry and choosing an arrival time. Shows the
 * coins the send spends and the change it creates, at the default arrival time's fee rate. From
 * here the customer can choose the coins with [SendCoinSelectionUiStateMachine].
 */
interface SelectCoinsUiStateMachine : StateMachine<SelectCoinsUiProps, ScreenModel>

/**
 * @property selectedOutPoints the coins the customer chose, or empty under automatic selection.
 * @property preBuiltPsbts the send's PSBTs in the pre-built PSBT flow
 * (`PreBuiltPsbtFlowFeatureFlag`), built for [selectedOutPoints]. Null outside that flow.
 * @property onSelectionChanged called with the new selection (empty for automatic) and, in the
 * pre-built PSBT flow, the PSBTs rebuilt for it. The caller passes them back as
 * [selectedOutPoints] and [preBuiltPsbts].
 * @property onContinue called when the customer continues with the current selection. Under
 * automatic selection, passes the coins BDK picked for the summary, so the send spends the coins
 * shown. Otherwise, or when the summary couldn't be built, passes an empty set.
 */
data class SelectCoinsUiProps(
  val account: FullAccount,
  val recipientAddress: BitcoinAddress,
  val sendAmount: BitcoinTransactionSendAmount,
  val exchangeRates: ImmutableList<ExchangeRate>?,
  val selectedOutPoints: Set<BdkOutPoint>,
  val preBuiltPsbts: PsbtsForSendAmount?,
  val onBack: () -> Unit,
  val onSelectionChanged: (
    selectedOutPoints: Set<BdkOutPoint>,
    preBuiltPsbts: PsbtsForSendAmount?,
  ) -> Unit,
  val onContinue: (automaticInputs: Set<BdkTxIn>) -> Unit,
)
