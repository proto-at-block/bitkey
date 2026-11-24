package build.wallet.changecommitment

import build.wallet.bitkey.keybox.Keybox
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.MutableStateFlow

class ChangeCommitmentEnrollmentServiceFake : ChangeCommitmentEnrollmentService {
  val pending = MutableStateFlow<Result<Boolean, Error>>(Ok(false))
  var result: Result<Unit, Error> = Ok(Unit)
  var calls = 0
  var authorizationRequest: ChangeCommitmentAuthorizationRequest? = null

  override fun requiresEnrollment(keybox: Keybox) = pending

  override suspend fun enroll(
    authorize: ChangeCommitmentAuthorizer,
    onProgress: (ChangeCommitmentRegistrationProgress) -> Unit,
  ): Result<Unit, Error> {
    calls++
    authorizationRequest?.let {
      val authorization = authorize.authorize(it)
      if (authorization.isErr) return Err(authorization.error)
    }
    return result
  }

  fun reset() {
    pending.value = Ok(false)
    result = Ok(Unit)
    calls = 0
    authorizationRequest = null
  }
}
