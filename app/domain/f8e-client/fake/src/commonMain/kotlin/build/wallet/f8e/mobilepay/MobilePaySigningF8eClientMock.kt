package build.wallet.f8e.mobilepay

import app.cash.turbine.Turbine
import app.cash.turbine.plusAssign
import bitkey.verification.TxVerificationApproval
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.f8e.F8eEnvironment
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

class MobilePaySigningF8eClientMock(
  turbine: (String) -> Turbine<Any>,
) : MobilePaySigningF8eClient {
  val signWithSpecificKeysetCalls =
    turbine("sign bitcoin transaction with f8e using specific keyset calls")

  var signWithSpecificKeysetResult: Result<Psbt, Error>? = null

  /** Runs during each signing, after it's recorded in [signWithSpecificKeysetCalls]. */
  var onSignWithSpecificKeyset: suspend () -> Unit = {}

  override suspend fun signWithSpecificKeyset(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    psbt: Psbt,
    grant: TxVerificationApproval?,
  ): Result<Psbt, Error> {
    signWithSpecificKeysetCalls += psbt to grant
    onSignWithSpecificKeyset()
    return signWithSpecificKeysetResult ?: Ok(psbt.copy(base64 = "${psbt.base64} ${signature(keysetId)}"))
  }

  val signTransactionsCalls = turbine("sign a page of sweep transactions with f8e calls")

  /** Answers each page. By default each PSBT is signed. */
  var onSignTransactions: (suspend (List<Psbt>) -> Result<List<SignTransactionsResult>, Error>)? = null

  override suspend fun signTransactions(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    psbts: List<Psbt>,
  ): Result<List<SignTransactionsResult>, Error> {
    signTransactionsCalls += psbts
    onSignTransactions?.let { return it(psbts) }
    return Ok(
      psbts.map { psbt ->
        SignTransactionsResult.Signed(
          txid = psbt.id,
          psbt = psbt.copy(base64 = "${psbt.base64} ${signature(keysetId)}")
        )
      }
    )
  }

  fun reset() {
    signWithSpecificKeysetResult = null
    onSignWithSpecificKeyset = {}
    onSignTransactions = null
  }
}

private fun signature(keysetId: String) = "is_server_signed($keysetId)"

fun Psbt.isServerSignedWithKeyset(keysetId: String) = this.base64.contains(signature(keysetId))

fun Psbt.isServerSignedWithActiveKeyset() =
  this.base64.contains(
    signature("ACTIVE")
  )

fun Psbt.isServerSigned() =
  Regex(
    """is_server_signed\(\S+\)"""
  ).containsMatchIn(this.base64)
