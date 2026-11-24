package build.wallet.changecommitment

import bitkey.account.HardwareType
import bitkey.auth.AccessToken
import bitkey.auth.AccountAuthTokens
import bitkey.auth.AuthTokenScope
import bitkey.auth.RefreshToken
import bitkey.privilegedactions.ActionProofFfiProviderFake
import bitkey.privilegedactions.ActionProofService
import bitkey.privilegedactions.ActionProofServiceFake
import build.wallet.auth.AuthTokensServiceFake
import build.wallet.bitcoin.keys.DescriptorPublicKey
import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.bitkey.auth.AppGlobalAuthPublicKeyMock
import build.wallet.bitkey.auth.HwAuthPublicKeyMock
import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.f8e.FullAccountIdMock
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.chaincode.delegation.ChaincodeDelegationResult
import build.wallet.chaincode.delegation.ChangeCommitmentServiceFake
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.chaincode.delegation.PublicKeyUtils
import build.wallet.crypto.PublicKey
import build.wallet.encrypt.SignatureVerifierMock
import build.wallet.encrypt.SignatureUtilsMock
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentF8eClientFake
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentResponse
import build.wallet.f8e.recovery.ListKeysetsF8eClientMock
import build.wallet.f8e.recovery.ListKeysetsResponse
import build.wallet.f8e.recovery.PrivateMultisigRemoteKeyset
import build.wallet.ktor.result.HttpError
import build.wallet.nfc.NfcException
import build.wallet.testing.shouldBeOk
import build.wallet.time.ClockFake
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.getError
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okio.ByteString.Companion.decodeHex
import uniffi.actionproof.Action
import kotlin.time.Duration.Companion.minutes

class ChangeCommitmentRegistrationServiceImplTests : FunSpec({
  val clock = ClockFake()
  val commitments = ChangeCommitmentServiceFake()
  val tokens = AuthTokensServiceFake()
  val proofFake = ActionProofServiceFake()
  val signedBindings = mutableListOf<String>()
  val proofs = object : ActionProofService by proofFake {
    override suspend fun cosignPayload(action: Action, preBuiltBindings: String, appAuthKey: PublicKey<AppGlobalAuthKey>) =
      proofFake.cosignPayload(action, preBuiltBindings, appAuthKey).also {
        action shouldBe Action.REGISTER_CHANGE_COMMITMENT
        signedBindings += preBuiltBindings
      }
  }
  val ffi = ActionProofFfiProviderFake()
  val register = RegisterChangeCommitmentF8eClientFake()
  val list = ListKeysetsF8eClientMock()
  val keys = object : PublicKeyUtils {
    override fun extractPublicKey(descriptorPublicKey: DescriptorPublicKey) =
      ChaincodeDelegationResult.Ok(descriptorPublicKey.xpub)
  }
  val verifier = SignatureVerifierMock()
  val service = ChangeCommitmentRegistrationServiceImpl(commitments, keys, tokens, proofs, ffi, register, list, clock, verifier, SignatureUtilsMock())
  val keyset = PrivateSpendingKeysetMock
  val root = "11".repeat(32)
  val window = ChangeCommitmentWindow(7, 12, 1)
  val request = ChangeCommitmentRegistrationRequest(
    FullAccountIdMock, F8eEnvironment.Development, AppGlobalAuthPublicKeyMock, HardwareType.W3, keyset, window, HwAuthPublicKeyMock
  )
  fun commitment(start: Long = 7, end: Long = 12) = ChangeCommitment(root, start, end, 1, clock.now())
  fun remote(commitment: ChangeCommitment? = commitment()) = PrivateMultisigRemoteKeyset(
    keysetId = keyset.f8eSpendingKeyset.keysetId,
    networkType = keyset.networkType.name,
    appPublicKey = keyset.appKey.key.xpub,
    hardwarePublicKey = keyset.hardwareKey.key.xpub,
    serverPublicKey = keyset.f8eSpendingKeyset.privateWalletRootXpub!!,
    changeCommitment = commitment
  )
  fun setRemote(remote: PrivateMultisigRemoteKeyset = remote(), activeKeysetId: String = remote.keysetId) {
    val keysets = if (activeKeysetId == remote.keysetId) listOf(remote)
    else listOf(remote, remote.copy(keysetId = activeKeysetId, changeCommitment = null))
    list.result = Ok(ListKeysetsResponse(keysets, null, emptyList(), activeKeysetId))
  }
  fun authorize(auth: ChangeCommitmentAuthorizationRequest): ChangeCommitmentAuthorization {
    if (auth.registration.hardwareType == HardwareType.W1) return ChangeCommitmentAuthorization(auth, "der-signature")
    val device = ChangeCommitmentDeviceResult(
      root.decodeHex().toByteArray().map { it.toUByte() }, 7u, 12u, List(64) { 0xaau }
    )
    return ChangeCommitmentAuthorization(auth, "aa".repeat(64), device)
  }
  suspend fun storeTokens(value: String = "token") {
    tokens.setTokens(FullAccountIdMock, AccountAuthTokens(AccessToken(value), RefreshToken("refresh"), clock.now() + 5.minutes), AuthTokenScope.Global)
  }

  beforeTest {
    verifier.reset()
    clock.reset()
    commitments.reset()
    tokens.reset()
    proofFake.reset()
    signedBindings.clear()
    ffi.reset()
    ffi.computeTokenBindingResult = "bb".repeat(32)
    register.reset()
    list.reset()
    commitments.changeCommitmentRootResult = ChaincodeDelegationResult.Ok(root)
    register.result = Ok(RegisterChangeCommitmentResponse(commitment()))
    storeTokens()
    setRemote()
  }

  test("W1 registers the local root using the exact token signed by hardware and no action proof") {
    val result = service.register(request.copy(hardwareType = HardwareType.W1), authorize = { Ok(authorize(it)) }).shouldBeOk()
    result.f8eSpendingKeyset.changeCommitment shouldBe commitment()
    val proof = register.calls.single().proof.shouldBeInstanceOf<PrivilegedActionProof.HwKeyProof>()
    proof.hwFactorProofOfPossession.accessToken shouldBe "token"
    register.calls.single().commitment.root shouldBe root
    signedBindings shouldBe emptyList()
  }

  test("W3 verifies the device root then co-signs the exact canonical context") {
    val progress = mutableListOf<ChangeCommitmentRegistrationProgress>()
    service.register(request, authorize = { Ok(authorize(it)) }, progress::add).shouldBeOk()
    signedBindings.single() shouldBe "eid=${keyset.f8eSpendingKeyset.keysetId},lv=1,n=a1,range=7..12,root=$root,tb=${"bb".repeat(32)}"
    val proof = register.calls.single().proof.shouldBeInstanceOf<PrivilegedActionProof.HwSignedAction>()
    proof.actionProof.signatures shouldBe listOf("aa".repeat(64), "a".repeat(128))
    progress shouldBe ChangeCommitmentRegistrationProgress.entries.toList()
  }

  test("mismatched root or range cannot be app-signed or posted") {
    for (device in listOf(
      authorize(ChangeCommitmentAuthorizationRequest(request, AccessToken("token"), "a1", "bb".repeat(32))).deviceCommitment!!.copy(root = List(32) { 0xffu }),
      authorize(ChangeCommitmentAuthorizationRequest(request, AccessToken("token"), "a1", "bb".repeat(32))).deviceCommitment!!.copy(rangeStart = 8u)
    )) {
      service.register(request, authorize = { Ok(ChangeCommitmentAuthorization(it, "aa".repeat(64), device)) }).getError() shouldBe ChangeCommitmentRegistrationError.Mismatch
    }
    signedBindings shouldBe emptyList()
    register.calls shouldBe emptyList()
  }

  test("signature over different context or from another hardware key is rejected before app signing") {
    verifier.isValid = false
    service.register(request, authorize = { Ok(authorize(it)) }).getError() shouldBe ChangeCommitmentRegistrationError.Mismatch
    signedBindings shouldBe emptyList()
    register.calls shouldBe emptyList()
  }

  test("a result from a different attempt is rejected") {
    val other = ChangeCommitmentAuthorizationRequest(request, AccessToken("token"), "a1", "bb".repeat(32))
    service.register(request, authorize = { Ok(authorize(other)) }).getError() shouldBe ChangeCommitmentRegistrationError.Mismatch
    register.calls shouldBe emptyList()
  }

  test("token changes during device confirmation require fresh hardware authorization") {
    service.register(request, authorize = {
      storeTokens("refreshed")
      Ok(authorize(it))
    }).getError() shouldBe ChangeCommitmentRegistrationError.AuthorizationExpired
    signedBindings shouldBe emptyList()
    register.calls shouldBe emptyList()
    service.register(request, authorize = { Ok(authorize(it)) }).shouldBeOk()
    ffi.computeTokenBindingCalls shouldBe listOf("token", "refreshed")
  }

  test("expired token is refreshed before a fresh authorization is created") {
    clock.advanceBy(10.minutes)
    tokens.refreshAccessTokenTokens = AccountAuthTokens(AccessToken("fresh"), RefreshToken("refresh"), clock.now() + 5.minutes)
    service.register(request, authorize = {
      it.accessToken.raw shouldBe "fresh"
      Ok(authorize(it))
    }).shouldBeOk()
    tokens.refreshAccessTokenCalls.size shouldBe 1
  }

  test("token expires during authorization without being refreshed or submitted with old signatures") {
    service.register(request, authorize = {
      clock.advanceBy(10.minutes)
      Ok(authorize(it))
    }).getError() shouldBe ChangeCommitmentRegistrationError.AuthorizationExpired
    register.calls shouldBe emptyList()
    tokens.refreshAccessTokenCalls shouldBe emptyList()
  }

  test("registration and restoration depend only on verified commitment metadata") {
    service.refresh(FullAccountIdMock, F8eEnvironment.Development, keyset)
      .shouldBeOk().f8eSpendingKeyset.changeCommitment shouldBe commitment()
    service.register(request, authorize = { Ok(authorize(it)) })
      .shouldBeOk().f8eSpendingKeyset.changeCommitment shouldBe commitment()
  }

  test("restoration supports the full fixed bound without a caller cap") {
    val full = commitment(0, ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE)
    setRemote(remote(full))
    service.refresh(request.accountId, request.f8eEnvironment, keyset).shouldBeOk()
      .f8eSpendingKeyset.changeCommitment shouldBe full
    register.calls shouldBe emptyList()
  }

  test("oversized registration is rejected before authorization and metadata restoration rejects it too") {
    val oversized = ChangeCommitmentWindow(0, ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE + 1, 1)
    service.register(request.copy(window = oversized), authorize = { error("Must not authorize an unsupported window") })
      .getError() shouldBe ChangeCommitmentRegistrationError.InvalidRequest
    register.calls shouldBe emptyList()
    setRemote(remote(commitment(oversized.rangeStart, oversized.rangeEnd)))
    service.refresh(request.accountId, request.f8eEnvironment, keyset).getError()
      .shouldBeInstanceOf<ChangeCommitmentRegistrationError.InvalidRequest>()
  }

  test("cached POST success does not overwrite a newer active commitment") {
    val newer = remote(commitment(8, 13))
    setRemote(newer)
    val error = service.register(request, authorize = { Ok(authorize(it)) }).getError().shouldBeInstanceOf<ChangeCommitmentRegistrationError.Superseded>()
    error.authoritativeKeyset.f8eSpendingKeyset.changeCommitment shouldBe newer.changeCommitment
    register.calls.size shouldBe 1
  }

  test("lost response is reconciled without a duplicate POST when the expected root is active") {
    register.result = Err(HttpError.NetworkError(IllegalStateException("lost response")))
    service.register(request.copy(hardwareType = HardwareType.W1), authorize = { Ok(authorize(it)) }).shouldBeOk()
    register.calls.size shouldBe 1
  }

  test("ambiguous W1 failure retains another verified window without a duplicate POST") {
    register.result = Err(HttpError.NetworkError(IllegalStateException("lost response")))
    val newer = remote(commitment(8, 13))
    setRemote(newer)
    val error = service.register(request.copy(hardwareType = HardwareType.W1), authorize = { Ok(authorize(it)) }).getError()
      .shouldBeInstanceOf<ChangeCommitmentRegistrationError.Superseded>()
    error.authoritativeKeyset.f8eSpendingKeyset.changeCommitment shouldBe newer.changeCommitment
    register.calls.size shouldBe 1
  }

  test("ambiguous failure with no active root retains the network error") {
    register.result = Err(HttpError.NetworkError(IllegalStateException("lost response")))
    setRemote(remote(null))
    service.register(request, authorize = { Ok(authorize(it)) }).getError()
      .shouldBeInstanceOf<ChangeCommitmentRegistrationError.NetworkFailure>()
    register.calls.size shouldBe 1
  }

  test("restore absent metadata succeeds without authorization or a POST") {
    setRemote(remote(null))
    val restored = service.refresh(request.accountId, request.f8eEnvironment, keyset).shouldBeOk()
    restored.f8eSpendingKeyset.changeCommitment shouldBe null
    register.calls shouldBe emptyList()
  }

  for (hasCommitment in listOf(false, true)) {
    test("refresh rejects an inactive keyset with matching keys and commitment present $hasCommitment") {
      setRemote(remote(if (hasCommitment) commitment() else null), activeKeysetId = "other-active-keyset")
      service.refresh(request.accountId, request.f8eEnvironment, keyset).getError()
        .shouldBe(ChangeCommitmentRegistrationError.Mismatch)
      register.calls shouldBe emptyList()
    }
  }

  test("registration cannot report success when the server changes active keysets during authorization") {
    service.refresh(request.accountId, request.f8eEnvironment, keyset).shouldBeOk()
    service.register(request, authorize = {
      setRemote(activeKeysetId = "other-active-keyset")
      Ok(authorize(it))
    }).getError().shouldBe(ChangeCommitmentRegistrationError.Mismatch)
    register.calls.size shouldBe 1
  }

  test("restore refuses a commitment for changed key material") {
    setRemote(remote().copy(appPublicKey = "wrong-key"))
    service.refresh(request.accountId, request.f8eEnvironment, keyset).getError() shouldBe ChangeCommitmentRegistrationError.Mismatch
    setRemote(remote().copy(changeCommitment = commitment().copy(root = "ff".repeat(32))))
    service.refresh(request.accountId, request.f8eEnvironment, keyset).getError() shouldBe ChangeCommitmentRegistrationError.Mismatch
  }

  test("cancellation and NFC failures release the operation for an explicit retry") {
    service.register(request, authorize = { Err(ChangeCommitmentRegistrationError.Cancelled) }).getError() shouldBe ChangeCommitmentRegistrationError.Cancelled
    service.register(request, authorize = { Err(NfcException.CanBeRetried.TagLost().asChangeCommitmentRegistrationError()) }).getError()
      .shouldBeInstanceOf<ChangeCommitmentRegistrationError.HardwareFailure>()
    service.register(request, authorize = { Err(NfcException.FeatureNotSupported().asChangeCommitmentRegistrationError()) }).getError() shouldBe ChangeCommitmentRegistrationError.UpgradeRequired
    register.calls shouldBe emptyList()
    service.register(request, authorize = { Ok(authorize(it)) }).shouldBeOk()
  }

  test("concurrent attempt is rejected and coroutine cancellation releases the lock") {
    coroutineScope {
      val entered = CompletableDeferred<Unit>()
      val running = launch {
        service.register(request, authorize = {
          entered.complete(Unit)
          awaitCancellation()
        })
      }
      entered.await()
      service.register(request, authorize = { Ok(authorize(it)) }).getError() shouldBe ChangeCommitmentRegistrationError.Busy
      running.cancelAndJoin()
      service.register(request, authorize = { Ok(authorize(it)) }).shouldBeOk()
    }
  }
})
