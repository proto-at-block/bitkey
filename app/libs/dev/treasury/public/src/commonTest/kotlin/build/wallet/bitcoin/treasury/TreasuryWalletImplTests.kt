package build.wallet.bitcoin.treasury

import app.cash.turbine.Turbine
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkTransaction
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.blockchain.BitcoinBlockchain
import build.wallet.bitcoin.blockchain.NoopBlockchainControl
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitcoin.transactions.BroadcastDetail
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.money.BitcoinMoney
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.Clock

class TreasuryWalletImplTests : FunSpec({
  test("fund retries a broadcast that loses a double-spend race") {
    val blockchain = FailingOnceBitcoinBlockchain(
      BdkError.Electrum(
        cause = null,
        message = "sendrawtransaction RPC error: bad-txns-inputs-missingorspent"
      )
    )
    val treasury = TreasuryWalletImpl(
      bitcoinBlockchain = blockchain,
      blockchainControl = NoopBlockchainControl(),
      spendingWallet = SpendingWalletMock({ Turbine() }).apply {
        balanceFlow.value = BitcoinBalanceFake
        createSignedPsbtResult = Ok(PsbtMock)
      },
      feeEstimator = BitcoinFeeRateEstimatorMock()
    )
    val destination = SpendingWalletMock({ Turbine() }).apply {
      balanceFlow.value = BitcoinBalanceFake
    }

    val result = treasury.fund(
      destinationWallet = destination,
      amount = BitcoinMoney.sats(10_000),
      waitForConfirmation = false
    )

    result.tx shouldBe PsbtMock
    blockchain.broadcastAttempts shouldBe 2
  }
})

private class FailingOnceBitcoinBlockchain(
  private val firstError: BdkError,
) : BitcoinBlockchain {
  var broadcastAttempts = 0

  override suspend fun broadcast(psbt: Psbt): Result<BroadcastDetail, BdkError> {
    broadcastAttempts++
    return if (broadcastAttempts == 1) {
      Err(firstError)
    } else {
      Ok(BroadcastDetail(broadcastTime = Clock.System.now(), transactionId = psbt.id))
    }
  }

  override suspend fun getLatestBlockHeight(): Result<Long, BdkError> = error("Not used")

  override suspend fun getLatestBlockHash(): Result<String, BdkError> = error("Not used")

  override suspend fun getTx(txid: BitcoinTransactionId): Result<BdkTransaction?, BdkError> =
    error("Not used")
}
