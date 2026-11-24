package build.wallet.f8e.mobilepay

import bitkey.f8e.error.F8eError
import bitkey.f8e.error.code.MobilePayErrorCode
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.limit.SpendingLimit
import build.wallet.platform.settings.Locale
import com.github.michaelbull.result.Result

interface MobilePaySpendingLimitF8eClient {
  /**
   * Asks the server to set up and establish the giving spending limit.
   * Returns [MobilePayChangeCommitmentError] for commitment policy rejections,
   * or the original networking error for other failures.
   */
  suspend fun setSpendingLimit(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    limit: SpendingLimit,
    proof: PrivilegedActionProof,
    locale: Locale,
  ): Result<Unit, Error>

  /**
   * Disables the user's Mobile Pay. Returns 405, if unavailable.
   */
  suspend fun disableMobilePay(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    proof: PrivilegedActionProof? = null,
  ): Result<Unit, F8eError<MobilePayErrorCode>>
}
