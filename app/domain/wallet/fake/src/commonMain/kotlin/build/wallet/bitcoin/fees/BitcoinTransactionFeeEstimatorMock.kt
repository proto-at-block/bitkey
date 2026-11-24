package build.wallet.bitcoin.fees

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.SIXTY_MINUTES
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.THIRTY_MINUTES
import build.wallet.bitkey.account.FullAccount
import build.wallet.money.BitcoinMoney
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.ionspin.kotlin.bignum.decimal.BigDecimal

class BitcoinTransactionFeeEstimatorMock(
  var feesResult: Result<Map<EstimatedTransactionPriority, Fee>, FeeEstimationError> =
    Ok(
      mapOf(
        FASTEST to Fee(BitcoinMoney.btc(BigDecimal.TEN)),
        THIRTY_MINUTES to Fee(BitcoinMoney.btc(BigDecimal.TWO)),
        SIXTY_MINUTES to Fee(BitcoinMoney.btc(BigDecimal.ONE))
      )
    ),
) : BitcoinTransactionFeeEstimator {
  var latestSelectedOutPoints: Set<BdkOutPoint>? = null
  var latestPreselectedInputs: Set<BdkTxIn>? = null

  override suspend fun getFeesForTransaction(
    priorities: List<EstimatedTransactionPriority>,
    account: FullAccount,
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    selectedOutPoints: Set<BdkOutPoint>,
    preselectedInputs: Set<BdkTxIn>,
  ): Result<Map<EstimatedTransactionPriority, Fee>, FeeEstimationError> {
    latestSelectedOutPoints = selectedOutPoints
    latestPreselectedInputs = preselectedInputs
    return feesResult
  }
}
