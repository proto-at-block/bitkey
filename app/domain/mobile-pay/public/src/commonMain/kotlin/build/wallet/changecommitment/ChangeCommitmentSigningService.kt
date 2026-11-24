package build.wallet.changecommitment

import bitkey.verification.TxVerificationApproval
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.account.FullAccount
import com.github.michaelbull.result.Result

/**
 * Final preparation and bounded signing of an already constructed, app-signed private transaction.
 *
 * The independent signing flag gates this entire flow, including reactive retries. When enabled,
 * MobilePayService routes private wallets here if enrollment is enabled or local verified
 * registration metadata exists. Turning enrollment off disables hardware remediation while
 * already enrolled wallets continue attaching proofs. A typed Required/InvalidProof rejection
 * without local metadata permits one refresh/proof retry without registration. Disabling signing
 * restores the legacy path without deleting metadata; server rollback protection must come first.
 *
 * Each send checks every actual final change output. Verified local metadata is reused when it
 * covers those outputs; missing coverage or a typed proof rejection refreshes it. Missing coverage
 * permits one explicit hardware authorization; the configured integer N (1..4096, default zero)
 * bounds that new window. Zero disables registration, not existing proofs. Replacement retains
 * previous coverage when it fits, otherwise centers coverage around the earliest actual output
 * with roughly half a window of future headroom, expanding backward as needed for all outputs.
 * A PSBT whose selected outputs cannot fit fails without rebuilding or changing outflow semantics.
 *
 * At most two logical signing attempts and one registration are allowed. The HTTP client retains
 * its normal transport retries and authentication refresh, so an attempt can issue multiple POSTs.
 * Only a typed required/invalid-proof rejection permits another proof attempt. Malformed details,
 * exhausted network retries, and server index-limit rejections are terminal to this flow.
 * M is exclusively server policy and is neither cached nor inferred here.
 *
 * Only PSBT tweak/proof fields change. Outputs, input signatures, transaction identity and the
 * verification grant remain intact; fee bumps enter with their own already built/signed PSBT.
 * Concurrent local sends fail Busy instead of queuing hardware prompts. Current-account checks
 * protect registration and metadata persistence, and metadata writes use compare-and-set.
 * Signing results and caller cancellation follow the normal client behavior. No commitment data
 * is added to cloud backups.
 */
interface ChangeCommitmentSigningService {
  /** Allow one unproved attempt and one proof retry after a typed rejection, without registration. */
  suspend fun signWithoutCommitment(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
  ): Result<Psbt, Error>

  suspend fun sign(
    account: FullAccount,
    psbt: Psbt,
    grant: TxVerificationApproval?,
    authorize: ChangeCommitmentAuthorizer?,
  ): Result<Psbt, Error>
}

sealed class ChangeCommitmentSigningError : Error() {
  data object AccountChanged : ChangeCommitmentSigningError()
  data object HardwareRequired : ChangeCommitmentSigningError()
  data object CoverageUnavailable : ChangeCommitmentSigningError()
  data object RetryExhausted : ChangeCommitmentSigningError()
}
