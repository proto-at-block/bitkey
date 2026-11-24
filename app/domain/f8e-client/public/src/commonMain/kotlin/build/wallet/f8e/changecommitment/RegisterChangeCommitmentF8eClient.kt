package build.wallet.f8e.changecommitment

import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.crypto.PublicKey
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.ktor.result.NetworkingError
import build.wallet.ktor.result.RedactedRequestBody
import build.wallet.ktor.result.RedactedResponseBody
import com.github.michaelbull.result.Result
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

interface RegisterChangeCommitmentF8eClient {
  suspend fun register(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    appAuthKey: PublicKey<AppGlobalAuthKey>,
    proof: PrivilegedActionProof,
    commitment: RegisterChangeCommitmentRequest,
  ): Result<RegisterChangeCommitmentResponse, NetworkingError>
}

/** M is server policy and must never be included in a registration request. */
@Serializable
data class RegisterChangeCommitmentRequest(
  val root: String,
  @SerialName("range_start") val rangeStart: Long,
  @SerialName("range_end") val rangeEnd: Long,
  @SerialName("leaf_version") val leafVersion: Int,
) : RedactedRequestBody {
  init {
    require(root.length == 64 && root.all { it in '0'..'9' || it in 'a'..'f' }) {
      "Invalid change commitment root"
    }
    require(rangeStart >= 0 && rangeStart < rangeEnd && rangeEnd <= 0x80000000L) {
      "Invalid change commitment range"
    }
    require(leafVersion == 1) { "Unsupported change commitment leaf version" }
  }
}

@Serializable
data class RegisterChangeCommitmentResponse(
  @SerialName("change_commitment") val changeCommitment: ChangeCommitment,
) : RedactedResponseBody
