package build.wallet.changecommitment

import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.f8e.F8eEnvironment
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result

class ChangeCommitmentRegistrationServiceFake : ChangeCommitmentRegistrationService {
  var registerResult: Result<SpendingKeyset, ChangeCommitmentRegistrationError> = Err(ChangeCommitmentRegistrationError.InvalidRequest)
  var refreshResult: Result<SpendingKeyset, ChangeCommitmentRegistrationError> = Err(ChangeCommitmentRegistrationError.InvalidRequest)
  val registerRequests = mutableListOf<ChangeCommitmentRegistrationRequest>()
  val refreshRequests = mutableListOf<SpendingKeyset>()

  override suspend fun register(
    request: ChangeCommitmentRegistrationRequest,
    authorize: ChangeCommitmentAuthorizer,
    onProgress: (ChangeCommitmentRegistrationProgress) -> Unit,
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
    registerRequests += request
    return registerResult
  }

  override suspend fun refresh(
    accountId: FullAccountId,
    f8eEnvironment: F8eEnvironment,
    spendingKeyset: SpendingKeyset,
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
    refreshRequests += spendingKeyset
    return refreshResult
  }

  fun reset() {
    registerRequests.clear()
    refreshRequests.clear()
    registerResult = Err(ChangeCommitmentRegistrationError.InvalidRequest)
    refreshResult = Err(ChangeCommitmentRegistrationError.InvalidRequest)
  }
}
