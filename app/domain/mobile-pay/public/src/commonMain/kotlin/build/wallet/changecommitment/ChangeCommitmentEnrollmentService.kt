package build.wallet.changecommitment

import build.wallet.bitkey.keybox.Keybox
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow

/** Mobile Pay enrollment; the send flow owns coverage renewal and terminal server rejections. */
interface ChangeCommitmentEnrollmentService {
  /** Whether this keyset needs verified metadata before Mobile Pay can be enabled or used. */
  fun requiresEnrollment(keybox: Keybox): Flow<Result<Boolean, Error>>

  /** Restore and verify existing metadata, or authorize a fresh registration for the current keyset. */
  suspend fun enroll(
    authorize: ChangeCommitmentAuthorizer,
    onProgress: (ChangeCommitmentRegistrationProgress) -> Unit = {},
  ): Result<Unit, Error>
}

/**
 * Enrollment failures that are not registration failures. [ChangeCommitmentEnrollmentService.enroll]
 * can also return a [ChangeCommitmentRegistrationError] or a lower-level account or database error.
 */
sealed class ChangeCommitmentEnrollmentError : Error() {
  /** The configured initial window size is missing, fractional or outside the supported range. */
  data object ConfigurationUnavailable : ChangeCommitmentEnrollmentError()

  /** The active keyset changed during enrollment, so the verified metadata was not saved. */
  data object AccountChanged : ChangeCommitmentEnrollmentError()

  /** Mobile Pay cannot be enabled or used until the current keyset is enrolled. */
  data object EnrollmentRequired : ChangeCommitmentEnrollmentError()

  /** There is no active or onboarding full account to enroll. */
  data object MissingAccount : ChangeCommitmentEnrollmentError()
}
