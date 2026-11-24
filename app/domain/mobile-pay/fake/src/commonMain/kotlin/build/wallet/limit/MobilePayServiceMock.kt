package build.wallet.limit

import app.cash.turbine.Turbine
import app.cash.turbine.plusAssign
import bitkey.verification.TxVerificationApproval
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.changecommitment.*
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.money.BitcoinMoney
import build.wallet.platform.settings.Locale
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.MutableStateFlow

class MobilePayServiceMock(
  turbine: (name: String) -> Turbine<Any?>,
) : MobilePayService {
  override val mobilePayData = MutableStateFlow<MobilePayData?>(null)

  val disableCalls = turbine("disable mobile pay calls")
  val signPsbtCalls = turbine("sign psbt with mobile pay calls")
  val signPsbtGrants = turbine("sign psbt associated grants")
  val getDailySpendingLimitStatusCalls = turbine("get daily spending limit calls")
  var disableResult: Result<Unit, Error> = Ok(Unit)
  var signPsbtWithMobilePayResult: Result<Psbt, Error>? = null
  var onSign: suspend (Psbt, TxVerificationApproval?) -> Unit = { _, _ -> }
  var authorizationRequest: ChangeCommitmentAuthorizationRequest? = null
  var keysetId: String? = null
  var status: DailySpendingLimitStatus = DailySpendingLimitStatus.RequiresHardware
  var onGetDailySpendingLimitStatus: ((BitcoinMoney) -> DailySpendingLimitStatus)? = null

  override suspend fun disable(): Result<Unit, Error> {
    disableCalls += Unit
    return disableResult
  }

  val deleteLocalCalls = turbine("delete local calls")

  override suspend fun deleteLocal(): Result<Unit, Error> {
    deleteLocalCalls += Unit
    return Ok(Unit)
  }

  override suspend fun signPsbtWithMobilePay(
    psbt: Psbt,
    grant: TxVerificationApproval?,
    authorizeChangeCommitment: ChangeCommitmentAuthorizer?,
  ): Result<Psbt, Error> {
    onSign(psbt, grant)
    authorizationRequest?.let { request ->
      val authorize = authorizeChangeCommitment
        ?: return Err(ChangeCommitmentSigningError.HardwareRequired)
      val authorization = authorize.authorize(request)
      if (authorization.isErr) return Err(authorization.error)
    }
    val signedPsbt = psbt.copy(base64 = "${psbt.base64} ${signature(keysetId ?: "")}")
    signPsbtCalls += signedPsbt
    signPsbtGrants += grant
    return signPsbtWithMobilePayResult ?: Ok(signedPsbt)
  }

  override fun getDailySpendingLimitStatus(
    transactionAmount: BitcoinMoney,
  ): DailySpendingLimitStatus {
    getDailySpendingLimitStatusCalls += transactionAmount
    return onGetDailySpendingLimitStatus?.invoke(transactionAmount) ?: status
  }

  override fun getDailySpendingLimitStatus(
    transactionAmount: BitcoinTransactionSendAmount,
  ): DailySpendingLimitStatus {
    getDailySpendingLimitStatusCalls += transactionAmount
    return status
  }

  val setLimitCalls = turbine("set mobile pay limit calls")
  var setLimitResult: Result<Unit, Error> = Ok(Unit)

  override suspend fun setLimit(
    spendingLimit: SpendingLimit,
    proof: PrivilegedActionProof,
    locale: Locale,
  ): Result<Unit, Error> {
    setLimitCalls += spendingLimit
    return setLimitResult
  }

  fun reset() {
    disableResult = Ok(Unit)
    setLimitResult = Ok(Unit)
    mobilePayData.value = null
    keysetId = null
    authorizationRequest = null
    onSign = { _, _ -> }
    signPsbtWithMobilePayResult = null
    status = DailySpendingLimitStatus.RequiresHardware
    onGetDailySpendingLimitStatus = null
  }

  private fun signature(keysetId: String) = "is_server_signed($keysetId)"
}
