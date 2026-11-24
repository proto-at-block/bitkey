package build.wallet.bitcoin.fees

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitkey.account.FullAccount
import build.wallet.money.Money
import com.github.michaelbull.result.Result

/**
 * Estimates the potential fee for a transaction given the criteria/priorities of the transaction
 */
interface BitcoinTransactionFeeEstimator {
  /**
   * Get fees for transaction as [Money] with BTC as currency
   *
   * @param priorities - the potential priorities for the transaction
   * @param recipientAddress - the potential recipient of the transaction
   * @param amount - the potential amount of the transaction
   * @param selectedOutPoints - UTXOs the customer manually selected. When non-empty, fees are
   * estimated for a transaction spending exactly these inputs, matching the PSBTs that
   * [BitcoinWalletService.createPsbtsForSendAmount] builds for the same selection.
   * @param preselectedInputs - under automatic selection, inputs the send will spend, with BDK
   * adding more if needed. Fees are estimated for a transaction that spends them, so a fee doesn't
   * fall short when they outnumber the inputs BDK would otherwise choose. Ignored when
   * [selectedOutPoints] is non-empty.
   * @return a map of  the estimated fees with the key being a given priority and the value [Money].
   * In the event a fee can't be found, it will be omitted from the map. For any other errors, this
   * will return an empty map
   */
  suspend fun getFeesForTransaction(
    priorities: List<EstimatedTransactionPriority>,
    account: FullAccount,
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    selectedOutPoints: Set<BdkOutPoint> = emptySet(),
    preselectedInputs: Set<BdkTxIn> = emptySet(),
  ): Result<Map<EstimatedTransactionPriority, Fee>, FeeEstimationError>

  /**
   * Indicates an error during the process of loading fee information
   */
  sealed class FeeEstimationError : Error() {
    /**
     * Indicates that there is currently no active account. This is likely due to
     * a developer error, or a bug.
     */
    data object NoActiveAccountError : FeeEstimationError()

    /**
     * There was an error getting the estimated fees
     */
    data class CannotGetFeesError(
      val isConnectivityError: Boolean,
    ) : FeeEstimationError()

    /**
     * There was an error getting the SpendingWallet
     */
    data object NoSpendingWalletFoundError : FeeEstimationError()

    /**
     * The user is attempting to construct a PSBT where they do not have all the outputs for (including fees).
     */
    data object InsufficientFundsError : FeeEstimationError()

    /**
     * The user is attempting to spend below the dust limit.
     */
    data object SpendingBelowDustLimitError : FeeEstimationError()

    /**
     * A generic error constructing the PSBT
     */
    data class CannotCreatePsbtError(
      override val message: String? = null,
    ) : FeeEstimationError()
  }
}
