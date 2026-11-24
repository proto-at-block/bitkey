package build.wallet.bitcoin.fees

import bitkey.datadog.DatadogRumMonitor
import bitkey.datadog.ErrorSource.Source
import build.wallet.bdk.bindings.BdkError.InsufficientFunds
import build.wallet.bdk.bindings.BdkError.OutputBelowDustLimit
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError.*
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.utxo.MultisigTransactionSize
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitkey.account.FullAccount
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.ensureNotNull
import build.wallet.ktor.result.HttpError
import build.wallet.logging.logError
import build.wallet.money.BitcoinMoney
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import com.github.michaelbull.result.onFailure
import com.ionspin.kotlin.bignum.integer.toBigInteger
import kotlin.math.ceil

@BitkeyInject(AppScope::class)
class BitcoinTransactionFeeEstimatorImpl(
  private val bitcoinFeeRateEstimator: BitcoinFeeRateEstimator,
  private val bitcoinWalletService: BitcoinWalletService,
  private val datadogRumMonitor: DatadogRumMonitor,
) : BitcoinTransactionFeeEstimator {
  override suspend fun getFeesForTransaction(
    priorities: List<EstimatedTransactionPriority>,
    account: FullAccount,
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    selectedOutPoints: Set<BdkOutPoint>,
    preselectedInputs: Set<BdkTxIn>,
  ): Result<Map<EstimatedTransactionPriority, Fee>, FeeEstimationError> {
    return coroutineBinding {
      // Fetch the fee rates for transaction priorities and use them to create transactions for each
      // of the priorities passed in the function
      val feeRates =
        bitcoinFeeRateEstimator.getEstimatedFeeRates(account.config.bitcoinNetworkType)
          .mapError {
            CannotGetFeesError(
              isConnectivityError = it is HttpError.NetworkError
            )
          }
          .bind()

      val wallet = bitcoinWalletService.spendingWallet().value
      ensureNotNull(wallet) { NoSpendingWalletFoundError }

      if (selectedOutPoints.isEmpty()) {
        estimateFromVsize(
          wallet = wallet,
          priorities = priorities,
          feeRates = feeRates,
          recipientAddress = recipientAddress,
          amount = amount,
          preselectedInputs = preselectedInputs
        ).bind()
      } else {
        buildFromSelection(
          wallet = wallet,
          priorities = priorities,
          feeRates = feeRates,
          recipientAddress = recipientAddress,
          amount = amount,
          selectedOutPoints = selectedOutPoints
        ).bind()
      }
    }
  }

  /**
   * Builds one PSBT at the minimum relay rate with automatic coin selection and scales its
   * estimated signed vsize by each priority's rate. The PSBT spends [preselectedInputs], so its
   * vsize counts every input the send will spend.
   */
  private suspend fun estimateFromVsize(
    wallet: SpendingWallet,
    priorities: List<EstimatedTransactionPriority>,
    feeRates: FeeRatesByPriority,
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    preselectedInputs: Set<BdkTxIn>,
  ): Result<Map<EstimatedTransactionPriority, Fee>, FeeEstimationError> =
    coroutineBinding {
      val coinSelectionStrategy = if (preselectedInputs.isEmpty()) {
        CoinSelectionStrategy.Default
      } else {
        CoinSelectionStrategy.Preselected(preselectedInputs)
      }
      val psbt =
        wallet
          .createPsbt(
            recipientAddress = recipientAddress,
            amount = amount,
            feePolicy = FeePolicy.MinRelayRate,
            coinSelectionStrategy = coinSelectionStrategy
          )
          .onFailure { error -> reportPsbtFailure(error, manualSelection = false) }
          .mapError { error -> error.toFeeEstimationError() }
          .bind()

      // Estimate the vsize of the transaction *after* witnesses have signed the transaction.
      // The PSBT is unsigned, so psbt.vsize has minimal witness data and approximates base_size.
      // We add the expected witness size to estimate the final signed vsize.
      // Formula reference: https://bitcoin.stackexchange.com/questions/87275/how-to-calculate-segwit-transaction-fee-in-bytes
      val unsignedVsize = psbt.vsize // Approximates base_size since witnesses are minimal
      val totalSize = (psbt.numOfInputs * MultisigTransactionSize.WITNESS_SIZE_BYTES) + unsignedVsize
      val weight = (3 * unsignedVsize) + totalSize
      val vsize = ceil(weight / 4.0)

      priorities.associateWith { priority ->
        val feeAmount = ceil(feeRates.forPriority(priority).satsPerVByte * vsize).toInt()
          .toBigInteger()
        Fee(amount = BitcoinMoney.sats(feeAmount))
      }
    }

  /**
   * Builds a PSBT from the selected inputs at each priority's rate and returns its fee. Each rate
   * is built directly, with no minimum relay rate preflight, because the send flow builds at the
   * requested rate too: a provider rate below the minimum relay rate can fund a selection that
   * the preflight would reject.
   *
   * Builds in the send flow's order, slowest first, and stops at the first failure: the send flow
   * needs the 60-minute PSBT to build anything and only builds a faster tier after the slower one,
   * so a later tier is unavailable even if its own rate could be funded. Requested priorities that
   * weren't built are omitted.
   */
  private suspend fun buildFromSelection(
    wallet: SpendingWallet,
    priorities: List<EstimatedTransactionPriority>,
    feeRates: FeeRatesByPriority,
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    selectedOutPoints: Set<BdkOutPoint>,
  ): Result<Map<EstimatedTransactionPriority, Fee>, FeeEstimationError> =
    coroutineBinding {
      val lastNeeded = SEND_FLOW_PRIORITY_ORDER.indexOfLast { it in priorities }
      val builtFees = mutableMapOf<EstimatedTransactionPriority, Fee>()
      var buildError: Throwable? = null
      for (priority in SEND_FLOW_PRIORITY_ORDER.take(lastNeeded + 1)) {
        val result = wallet.feeAtRate(
          recipientAddress = recipientAddress,
          amount = amount,
          feeRate = feeRates.forPriority(priority),
          selectedOutPoints = selectedOutPoints
        )
        val fee = result.get()
        if (fee == null) {
          buildError = result.getError()
          break
        }
        builtFees[priority] = fee
      }
      val fees = priorities.mapNotNull { priority -> builtFees[priority]?.let { priority to it } }
        .toMap()

      // An empty map tells callers to continue without fee options, so fail instead when the
      // selection can't fund any requested priority.
      val error = buildError
      if (fees.isEmpty() && error != null) {
        reportPsbtFailure(error, manualSelection = true)
        Err(error.toFeeEstimationError()).bind()
      }

      fees
    }

  /**
   * BDK error messages and their causes can include wallet amounts and outpoints, such as the
   * needed and available values on insufficient funds or an unknown selected UTXO. Logs and
   * reports only the error type, never the raw message or cause.
   */
  private fun reportPsbtFailure(
    error: Throwable,
    manualSelection: Boolean,
  ) {
    val errorType = error.typeName()
    logError {
      "Error creating psbt for fee estimation " +
        "(error_type=$errorType, manual_selection=$manualSelection)"
    }
    datadogRumMonitor.addError(
      message = "Cannot create PSBT: $errorType",
      source = Source,
      attributes = mapOf(
        "error_type" to errorType,
        "manual_selection" to manualSelection.toString()
      )
    )
  }
}

/** The order `BitcoinWalletService.createPsbtsForSendAmount` builds priorities in. */
private val SEND_FLOW_PRIORITY_ORDER = listOf(
  EstimatedTransactionPriority.SIXTY_MINUTES,
  EstimatedTransactionPriority.THIRTY_MINUTES,
  EstimatedTransactionPriority.FASTEST
)

private fun FeeRatesByPriority.forPriority(priority: EstimatedTransactionPriority): FeeRate =
  when (priority) {
    EstimatedTransactionPriority.FASTEST -> fastestFeeRate
    EstimatedTransactionPriority.THIRTY_MINUTES -> halfHourFeeRate
    EstimatedTransactionPriority.SIXTY_MINUTES -> hourFeeRate
  }

/**
 * Returns the fee of a PSBT built from the selected inputs at [feeRate].
 *
 * With fixed inputs, this is the fee the send flow pays at that rate. The vsize-based estimate
 * can be off in either direction: a remainder below the dust limit goes to the miner instead of
 * a change output, which raises the fee, and dropping the change output shrinks the transaction.
 * A send-all drain output can also fall below dust at a faster rate, so that rate can't be built.
 */
private suspend fun SpendingWallet.feeAtRate(
  recipientAddress: BitcoinAddress,
  amount: BitcoinTransactionSendAmount,
  feeRate: FeeRate,
  selectedOutPoints: Set<BdkOutPoint>,
): Result<Fee, Throwable> =
  createPsbt(
    recipientAddress = recipientAddress,
    amount = amount,
    feePolicy = FeePolicy.Rate(feeRate),
    coinSelectionStrategy = CoinSelectionStrategy.ManuallySelected(selectedOutPoints)
  ).map { it.fee }

/**
 * Maps a PSBT build failure to an estimation error that carries only the BDK error type. BDK
 * messages and causes can include wallet amounts and outpoints.
 */
private fun Throwable.toFeeEstimationError(): FeeEstimationError =
  when (this) {
    is OutputBelowDustLimit -> SpendingBelowDustLimitError
    is InsufficientFunds -> FeeEstimationError.InsufficientFundsError
    else -> CannotCreatePsbtError("Cannot create PSBT (${typeName()})")
  }

private fun Throwable.typeName(): String = this::class.simpleName ?: "Unknown"
