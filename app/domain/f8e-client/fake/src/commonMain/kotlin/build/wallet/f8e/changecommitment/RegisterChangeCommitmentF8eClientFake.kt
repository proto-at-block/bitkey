package build.wallet.f8e.changecommitment

import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.crypto.PublicKey
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.ktor.result.HttpError
import build.wallet.ktor.result.NetworkingError
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result

class RegisterChangeCommitmentF8eClientFake : RegisterChangeCommitmentF8eClient {
  var result: Result<RegisterChangeCommitmentResponse, NetworkingError> = unconfigured()
  val calls = mutableListOf<Call>()

  data class Call(
    val environment: F8eEnvironment,
    val accountId: FullAccountId,
    val keysetId: String,
    val appAuthKey: PublicKey<AppGlobalAuthKey>,
    val proof: PrivilegedActionProof,
    val commitment: RegisterChangeCommitmentRequest,
  )

  override suspend fun register(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    appAuthKey: PublicKey<AppGlobalAuthKey>,
    proof: PrivilegedActionProof,
    commitment: RegisterChangeCommitmentRequest,
  ): Result<RegisterChangeCommitmentResponse, NetworkingError> {
    calls += Call(f8eEnvironment, fullAccountId, keysetId, appAuthKey, proof, commitment)
    return result
  }

  fun reset() {
    calls.clear()
    result = unconfigured()
  }

  private fun unconfigured() = Err(
    HttpError.UnhandledException(IllegalStateException("Configure registration response"))
  )
}
