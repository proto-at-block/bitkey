package build.wallet.changecommitment

import bitkey.account.HardwareType
import bitkey.auth.AccessToken
import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.bitkey.hardware.HwAuthPublicKey
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.crypto.PublicKey
import build.wallet.f8e.F8eEnvironment
import com.github.michaelbull.result.Result

/** Registers one explicitly selected window. Callers own enrollment and renewal policy. */
interface ChangeCommitmentRegistrationService {
  /**
   * Registers [request]'s window, using [authorize] for the hardware approval.
   * Coroutine cancellation propagates and releases the operation lock. An expired authorization
   * requires a new call (and a fresh hardware approval); signatures are never reused with a new JWT.
   * The returned keyset always comes from a metadata GET after registration, never a cached POST response.
   */
  suspend fun register(
    request: ChangeCommitmentRegistrationRequest,
    authorize: ChangeCommitmentAuthorizer,
    onProgress: (ChangeCommitmentRegistrationProgress) -> Unit = {},
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError>

  /** Restore authoritative metadata and verify its root against local derivation material without a tap. */
  suspend fun refresh(
    accountId: FullAccountId,
    f8eEnvironment: F8eEnvironment,
    spendingKeyset: SpendingKeyset,
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError>
}

/**
 * Obtains the hardware approval for one registration attempt.
 *
 * Implementations run the hardware operation through the existing NFC confirmation UI. They must
 * return only after the interaction completes, or return [ChangeCommitmentRegistrationError.Cancelled].
 * The returned [ChangeCommitmentAuthorization.request] must be the [request] passed in.
 */
fun interface ChangeCommitmentAuthorizer {
  suspend fun authorize(
    request: ChangeCommitmentAuthorizationRequest,
  ): Result<ChangeCommitmentAuthorization, ChangeCommitmentRegistrationError>
}

data class ChangeCommitmentRegistrationRequest(
  val accountId: FullAccountId,
  val f8eEnvironment: F8eEnvironment,
  val appAuthKey: PublicKey<AppGlobalAuthKey>,
  val hardwareType: HardwareType,
  val spendingKeyset: SpendingKeyset,
  val window: ChangeCommitmentWindow,
  val hardwareAuthKey: HwAuthPublicKey,
)

/** An ephemeral authorization context; do not persist it or carry it into a new registration attempt. */
class ChangeCommitmentAuthorizationRequest(
  val registration: ChangeCommitmentRegistrationRequest,
  val accessToken: AccessToken,
  val nonce: String,
  val tokenBinding: String,
)

/** The request identity binds the completion to its original authorization attempt. */
class ChangeCommitmentAuthorization(
  val request: ChangeCommitmentAuthorizationRequest,
  val hardwareSignature: String,
  val deviceCommitment: ChangeCommitmentDeviceResult? = null,
)

enum class ChangeCommitmentRegistrationProgress {
  ComputingRoot,
  AwaitingHardware,
  VerifyingHardware,
  Registering,
  RefreshingMetadata,
}

sealed class ChangeCommitmentRegistrationError : Error() {
  data object Cancelled : ChangeCommitmentRegistrationError()
  data object UpgradeRequired : ChangeCommitmentRegistrationError()
  data object Mismatch : ChangeCommitmentRegistrationError()
  data object AuthorizationExpired : ChangeCommitmentRegistrationError()
  data object Busy : ChangeCommitmentRegistrationError()
  data object InvalidRequest : ChangeCommitmentRegistrationError()
  data object MissingKeyset : ChangeCommitmentRegistrationError()
  data class Superseded(val authoritativeKeyset: SpendingKeyset) : ChangeCommitmentRegistrationError()
  data class HardwareFailure(override val cause: Throwable) : ChangeCommitmentRegistrationError()
  data class NetworkFailure(override val cause: Throwable) : ChangeCommitmentRegistrationError()
  data class InternalFailure(override val cause: Throwable) : ChangeCommitmentRegistrationError()
}

/** Exact typed content returned by the device, before local verification and app co-signing. */
data class ChangeCommitmentDeviceResult(
  val root: List<UByte>,
  val rangeStart: UInt,
  val rangeEnd: UInt,
  val signature: List<UByte>,
)
