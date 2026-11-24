package build.wallet.statemachine.send.fee

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.money.exchange.ExchangeRate
import build.wallet.statemachine.core.BodyModel
import build.wallet.statemachine.core.StateMachine
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap

interface FeeSelectionUiStateMachine : StateMachine<FeeSelectionUiProps, BodyModel>

/**
 * @property fiatCurrency: The fiat currency to convert BTC amounts to and from.
 * @property preBuiltPsbts: Pre-built PSBTs for different transaction priorities. When provided,
 *   the state machine will use these PSBTs instead of creating new ones.
 * @property selectedOutPoints: UTXOs the customer picked. When non-empty, fees are estimated for
 *   spending exactly these UTXOs, and a send-all is checked against their total instead of the
 *   wallet balance.
 * @property automaticInputs: Under automatic selection, the coins the coin step showed. Fees are
 *   estimated for a transaction that spends them, since confirmation spends them too.
 */
data class FeeSelectionUiProps(
  val recipientAddress: BitcoinAddress,
  val sendAmount: BitcoinTransactionSendAmount,
  val exchangeRates: ImmutableList<ExchangeRate>?,
  val preselectedPriority: EstimatedTransactionPriority? = null,
  val preBuiltPsbts: PsbtsForSendAmount? = null,
  val selectedOutPoints: Set<BdkOutPoint> = emptySet(),
  val automaticInputs: Set<BdkTxIn> = emptySet(),
  val onBack: () -> Unit,
  val onContinue: (
    EstimatedTransactionPriority,
    ImmutableMap<EstimatedTransactionPriority, Fee>,
  ) -> Unit,
)
