package build.wallet.changecommitment

import bitkey.account.HardwareType
import bitkey.auth.AccessToken
import build.wallet.bitkey.auth.AppGlobalAuthPublicKeyMock
import build.wallet.bitkey.auth.HwAuthPublicKeyMock
import build.wallet.bitkey.f8e.FullAccountIdMock
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.F8eEnvironment
import build.wallet.nfc.NfcException
import build.wallet.nfc.NfcSession
import build.wallet.nfc.NfcSessionFake
import build.wallet.nfc.W3NfcCommandsMock
import build.wallet.nfc.platform.ConfirmationHandles
import build.wallet.nfc.platform.ConfirmationResult
import build.wallet.nfc.platform.HardwareInteraction
import build.wallet.nfc.platform.NfcCommands
import build.wallet.nfc.platform.W3NfcCommands
import build.wallet.nfc.platform.confirmationResultMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import okio.ByteString

class ChangeCommitmentAuthorizationTransactionProviderImplTests : FunSpec({
  val provider = ChangeCommitmentAuthorizationTransactionProviderImpl()
  val session = NfcSessionFake()
  val commandBase = W3NfcCommandsMock(turbines::create)
  val registration = ChangeCommitmentRegistrationRequest(
    FullAccountIdMock, F8eEnvironment.Development, AppGlobalAuthPublicKeyMock, HardwareType.W3,
    PrivateSpendingKeysetMock, ChangeCommitmentWindow(7, 12, 1), HwAuthPublicKeyMock
  )
  fun request(type: HardwareType = HardwareType.W3) = ChangeCommitmentAuthorizationRequest(
    registration.copy(hardwareType = type), AccessToken("exact-token"), "nonce", "binding"
  )
  val handles = ConfirmationHandles(listOf(1u), listOf(2u))
  val commitment = ConfirmationResult.DeriveChangeCommitment(List(32) { 3u }, 7u, 12u, List(64) { 4u })

  test("W1 signs the captured token without invoking a W3 action") {
    var captured: String? = null
    val commands = object : NfcCommands by commandBase {
      override suspend fun signChallenge(session: NfcSession, challenge: ByteString): String {
        captured = challenge.utf8()
        return "hardware-signature"
      }
    }
    val attempt = request(HardwareType.W1)
    val result = provider(attempt)(session, commands).shouldBeInstanceOf<HardwareInteraction.Completed<ChangeCommitmentAuthorization>>()
    result.result.request shouldBe attempt
    result.result.hardwareSignature shouldBe "hardware-signature"
    result.result.deviceCommitment shouldBe null
    captured shouldBe "exact-token"
  }

  test("W3 uses the dedicated operation and preserves confirmation handles and pending or denied outcomes") {
    val commands = object : W3NfcCommands by commandBase {
      override suspend fun deriveChangeCommitment(
        session: NfcSession, version: UInt, rangeStart: UInt, rangeCount: UInt,
        leafVersion: UInt, entityId: String, nonce: String, tokenBinding: String,
      ): HardwareInteraction<ConfirmationResult.DeriveChangeCommitment> {
        listOf(version, rangeStart, rangeCount, leafVersion) shouldBe listOf(1u, 7u, 5u, 1u)
        entityId shouldBe registration.spendingKeyset.f8eSpendingKeyset.keysetId
        nonce shouldBe "nonce"
        tokenBinding shouldBe "binding"
        return HardwareInteraction.RequiresConfirmation(
          handles,
          confirmationResultMapper<ConfirmationResult.DeriveChangeCommitment> {
            when (it) {
              is ConfirmationResult.DeriveChangeCommitment -> HardwareInteraction.Completed(it)
              else -> throw when (it) {
                ConfirmationResult.Pending -> NfcException.ConfirmationPending()
                ConfirmationResult.Denied -> NfcException.UserDenied()
                else -> NfcException.CommandError(message = "Wrong result")
              }
            }
          }
        )
      }
    }
    val attempt = request()
    val pending = provider(attempt)(session, commands).shouldBeInstanceOf<HardwareInteraction.RequiresConfirmation<*>>()
    pending.handles shouldBe handles
    shouldThrow<NfcException.ConfirmationPending> { pending.mapResult.mapResult(ConfirmationResult.Pending) }
    shouldThrow<NfcException.UserDenied> { pending.mapResult.mapResult(ConfirmationResult.Denied) }
    val completed = pending.mapResult.mapResult(commitment).shouldBeInstanceOf<HardwareInteraction.Completed<ChangeCommitmentAuthorization>>()
    completed.result.request shouldBe attempt
    completed.result.deviceCommitment shouldBe ChangeCommitmentDeviceResult(commitment.root, 7u, 12u, commitment.signature)
  }

  test("unsupported W3 command returns upgrade-required without a generic action-proof fallback") {
    val commands = object : W3NfcCommands by commandBase {}
    shouldThrow<NfcException.FeatureNotSupported> { provider(request())(session, commands) }
      .asChangeCommitmentRegistrationError() shouldBe ChangeCommitmentRegistrationError.UpgradeRequired
  }

  test("W3 synchronous results cannot bypass confirmation") {
    val commands = object : W3NfcCommands by commandBase {
      override suspend fun deriveChangeCommitment(
        session: NfcSession, version: UInt, rangeStart: UInt, rangeCount: UInt,
        leafVersion: UInt, entityId: String, nonce: String, tokenBinding: String,
      ) = HardwareInteraction.Completed(commitment)
    }
    shouldThrow<NfcException.CommandError> { provider(request())(session, commands) }
  }
})
