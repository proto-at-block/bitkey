package build.wallet.f8e.mobilepay

import bitkey.f8e.error.F8eClientErrorResponse
import bitkey.f8e.error.code.MobilePayErrorCode
import build.wallet.catchingResult
import build.wallet.ktor.result.HttpError
import build.wallet.ktor.result.NetworkingError
import build.wallet.ktor.result.bodyResult
import com.github.michaelbull.result.get
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val detailJson = Json { ignoreUnknownKeys = true }

internal suspend fun NetworkingError.toChangeCommitmentError(): Error {
  if (this !is HttpError.ClientError) return this
  val rejection = response.bodyResult<F8eClientErrorResponse<MobilePayErrorCode>>()
    .get()?.errors?.singleOrNull() ?: return this
  return when (rejection.code) {
    MobilePayErrorCode.CHANGE_COMMITMENT_REQUIRED -> MobilePayChangeCommitmentError.CommitmentRequired
    MobilePayErrorCode.CHANGE_PROOF_INVALID -> {
      val range = rejection.detail?.let {
        catchingResult { detailJson.decodeFromString<ProofInvalidDetail>(it) }.get()
      }
      if (range != null && range.hasValidRange()) {
        MobilePayChangeCommitmentError.InvalidProof(range.rangeStart, range.rangeEnd)
      } else {
        MobilePayChangeCommitmentError.MalformedDetails(rejection.code.name)
      }
    }
    // The code alone is authoritative; numeric policy details are neither required nor cached.
    MobilePayErrorCode.CHANGE_INDEX_LIMIT_EXCEEDED -> MobilePayChangeCommitmentError.IndexLimitExceeded
    MobilePayErrorCode.NO_SPENDING_LIMIT_EXISTS -> this
  }
}

@Serializable
private data class ProofInvalidDetail(val rangeStart: Long, val rangeEnd: Long) {
  fun hasValidRange(): Boolean =
    rangeStart >= 0 && rangeStart < rangeEnd && rangeEnd <= 0x80000000L
}
