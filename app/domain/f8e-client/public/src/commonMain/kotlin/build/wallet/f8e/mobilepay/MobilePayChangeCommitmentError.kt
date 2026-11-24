package build.wallet.f8e.mobilepay

/** Typed server rejections; callers must never treat ceiling exhaustion as a window renewal. */
sealed class MobilePayChangeCommitmentError : Error() {
  data object CommitmentRequired : MobilePayChangeCommitmentError()

  data class InvalidProof(
    val rangeStart: Long,
    val rangeEnd: Long,
  ) : MobilePayChangeCommitmentError()

  /** Terminal spend rejection. Registering another window cannot raise the server's limit. */
  data object IndexLimitExceeded : MobilePayChangeCommitmentError()

  /** A recognized proof rejection with unusable details still fails without guessing a range. */
  data class MalformedDetails(val code: String) : MobilePayChangeCommitmentError()
}
