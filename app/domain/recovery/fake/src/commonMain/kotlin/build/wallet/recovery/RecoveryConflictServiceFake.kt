package build.wallet.recovery

import app.cash.turbine.Turbine
import app.cash.turbine.plusAssign
import build.wallet.bitkey.f8e.FullAccountId
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

class RecoveryConflictServiceFake(
  turbine: (String) -> Turbine<Any>,
) : RecoveryConflictService {
  var cancelResult: Result<Unit, RecoveryConflictServiceError> = Ok(Unit)

  val cancelRecoveryConflictCalls = turbine("cancel recovery conflict calls")

  override suspend fun cancelRecoveryConflict(
    fullAccountId: FullAccountId,
  ): Result<Unit, RecoveryConflictServiceError> {
    cancelRecoveryConflictCalls += fullAccountId
    return cancelResult
  }

  fun reset() {
    cancelResult = Ok(Unit)
  }
}
