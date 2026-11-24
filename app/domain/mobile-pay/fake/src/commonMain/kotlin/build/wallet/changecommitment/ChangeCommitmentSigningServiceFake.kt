package build.wallet.changecommitment

import bitkey.verification.TxVerificationApproval
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.account.FullAccount
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

class ChangeCommitmentSigningServiceFake : ChangeCommitmentSigningService {
  var result: Result<Psbt, Error>? = null
  val authorizationAvailable = mutableListOf<Boolean>()
  val unprovedPsbts = mutableListOf<Psbt>()
  override suspend fun signWithoutCommitment(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
  ): Result<Psbt, Error> {
    unprovedPsbts += psbt
    return result ?: Ok(psbt)
  }
  val psbts = mutableListOf<Psbt>()
  override suspend fun sign(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
    authorize: ChangeCommitmentAuthorizer?,
  ): Result<Psbt, Error> {
    psbts += psbt
    authorizationAvailable += (authorize != null)
    return result ?: Ok(psbt)
  }
  fun reset() {
    result = null
    unprovedPsbts.clear()
    psbts.clear()
    authorizationAvailable.clear()
  }
}
