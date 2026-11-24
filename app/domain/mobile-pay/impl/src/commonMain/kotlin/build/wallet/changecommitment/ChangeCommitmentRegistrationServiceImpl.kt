package build.wallet.changecommitment

import bitkey.account.HardwareType
import bitkey.auth.AccountAuthTokens
import bitkey.auth.AuthTokenScope
import bitkey.privilegedactions.ActionProofFfiProvider
import bitkey.privilegedactions.ActionProofService
import build.wallet.auth.AuthTokensService
import build.wallet.bitcoin.keys.DescriptorPublicKey
import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.catchingResult
import build.wallet.chaincode.delegation.ChangeCommitmentKeyset
import build.wallet.chaincode.delegation.ChangeCommitmentService
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.chaincode.delegation.PublicKeyUtils
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.encrypt.SignatureUtils
import build.wallet.encrypt.SignatureVerifier
import build.wallet.encrypt.verifyEcdsaResult
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.auth.HwFactorProofOfPossession
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentF8eClient
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentRequest
import build.wallet.f8e.recovery.ListKeysetsF8eClient
import build.wallet.f8e.recovery.PrivateMultisigRemoteKeyset
import build.wallet.ktor.result.HttpError
import build.wallet.toByteString
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.mapError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import uniffi.actionproof.Action
import uniffi.actionproof.ContextBindingPair
import kotlin.time.Duration.Companion.seconds

@BitkeyInject(AppScope::class)
class ChangeCommitmentRegistrationServiceImpl(
  private val changeCommitmentService: ChangeCommitmentService,
  private val publicKeyUtils: PublicKeyUtils,
  private val authTokensService: AuthTokensService,
  private val actionProofService: ActionProofService,
  private val actionProofFfiProvider: ActionProofFfiProvider,
  private val registerClient: RegisterChangeCommitmentF8eClient,
  private val listKeysetsClient: ListKeysetsF8eClient,
  private val clock: Clock,
  private val signatureVerifier: SignatureVerifier,
  private val signatureUtils: SignatureUtils,
) : ChangeCommitmentRegistrationService {
  // NFC and the shared native tree cache each have one active operation. A conflicting request
  // fails explicitly instead of queueing a surprise hardware prompt after the caller leaves.
  private val operation = Mutex()

  override suspend fun register(
    request: ChangeCommitmentRegistrationRequest,
    authorize: ChangeCommitmentAuthorizer,
    onProgress: (ChangeCommitmentRegistrationProgress) -> Unit,
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
    if (!operation.tryLock()) return Err(ChangeCommitmentRegistrationError.Busy)
    return try {
      registerLocked(request, authorize, onProgress)
    } finally {
      operation.unlock()
    }
  }

  private suspend fun registerLocked(
    request: ChangeCommitmentRegistrationRequest,
    authorize: ChangeCommitmentAuthorizer,
    onProgress: (ChangeCommitmentRegistrationProgress) -> Unit,
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
    val keyset = request.spendingKeyset
    val keysetId = keyset.f8eSpendingKeyset.keysetId
    if (!request.window.isValid() || !keysetId.isValidBindingId()) {
      return Err(ChangeCommitmentRegistrationError.InvalidRequest)
    }
    onProgress(ChangeCommitmentRegistrationProgress.ComputingRoot)
    val expectedRoot = root(keyset, request.window).getOrElse { return Err(it) }
    val tokens = authorizationTokens(request).getOrElse { return Err(it) }
    val binding = catchingResult {
      actionProofFfiProvider.computeTokenBinding(tokens.accessToken.raw)
    }.mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    val authorizationRequest = ChangeCommitmentAuthorizationRequest(
      registration = request,
      accessToken = tokens.accessToken,
      nonce = actionProofService.generateNonce(),
      tokenBinding = binding
    )
    onProgress(ChangeCommitmentRegistrationProgress.AwaitingHardware)
    val authorized = authorize.authorize(authorizationRequest).getOrElse { return Err(it) }
    if (authorized.request !== authorizationRequest) return Err(ChangeCommitmentRegistrationError.Mismatch)
    onProgress(ChangeCommitmentRegistrationProgress.VerifyingHardware)
    val proof = authorizationProof(authorizationRequest, authorized, tokens, expectedRoot)
      .getOrElse { return Err(it) }
    if (!authorizationStillCurrent(request, tokens).getOrElse { return Err(it) }) {
      return Err(ChangeCommitmentRegistrationError.AuthorizationExpired)
    }
    return submitAndRefresh(request, proof, expectedRoot, onProgress)
  }

  private fun String.isValidBindingId(): Boolean =
    isNotEmpty() && encodeToByteArray().size <= 64 && none { it in setOf(',', '=', '\u0000', '\u001f') }

  private fun ChangeCommitment?.matchesRegistration(root: String, window: ChangeCommitmentWindow): Boolean {
    if (this == null || this.root != root) return false
    return rangeStart == window.rangeStart && rangeEnd == window.rangeEnd && leafVersion == window.leafVersion
  }

  private fun ChangeCommitmentDeviceResult.matchesAuthorization(
    authorized: ChangeCommitmentAuthorization,
    expectedRoot: String,
  ): Boolean {
    if (root.toByteString().hex() != expectedRoot || signature.toByteString().hex() != authorized.hardwareSignature) return false
    val window = authorized.request.registration.window
    return rangeStart.toLong() == window.rangeStart && rangeEnd.toLong() == window.rangeEnd
  }

  private suspend fun authorizationProof(
    authorizationRequest: ChangeCommitmentAuthorizationRequest,
    authorized: ChangeCommitmentAuthorization,
    tokens: AccountAuthTokens,
    expectedRoot: String,
  ): Result<PrivilegedActionProof, ChangeCommitmentRegistrationError> = when (authorizationRequest.registration.hardwareType) {
    HardwareType.W1 -> {
      if (authorized.deviceCommitment != null) Err(ChangeCommitmentRegistrationError.Mismatch)
      else Ok(PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession(authorized.hardwareSignature, tokens.accessToken.raw)))
    }
    HardwareType.W3 -> w3ActionProof(authorizationRequest, authorized, tokens, expectedRoot)
  }

  private suspend fun w3ActionProof(
    authorizationRequest: ChangeCommitmentAuthorizationRequest,
    authorized: ChangeCommitmentAuthorization,
    tokens: AccountAuthTokens,
    expectedRoot: String,
  ): Result<PrivilegedActionProof, ChangeCommitmentRegistrationError> {
    val request = authorizationRequest.registration
    val device = authorized.deviceCommitment ?: return Err(ChangeCommitmentRegistrationError.Mismatch)
    if (!device.matchesAuthorization(authorized, expectedRoot)) return Err(ChangeCommitmentRegistrationError.Mismatch)
    if (!authorizationStillCurrent(request, tokens).getOrElse { return Err(it) }) {
      return Err(ChangeCommitmentRegistrationError.AuthorizationExpired)
    }
    // Build the canonical context ourselves from this attempt, never from hardware-supplied
    // text. Root recomputation binds it to these three local keys and their derivation paths.
    val keysetId = request.spendingKeyset.f8eSpendingKeyset.keysetId
    val bindings = "eid=$keysetId,lv=${request.window.leafVersion},n=${authorizationRequest.nonce}," +
      "range=${request.window.rangeStart}..${request.window.rangeEnd},root=$expectedRoot,tb=${authorizationRequest.tokenBinding}"
    val payload = catchingResult {
      actionProofFfiProvider.buildPayload(
        Action.REGISTER_CHANGE_COMMITMENT,
        null,
        bindings.split(",").map { pair ->
          val (name, value) = pair.split("=", limit = 2)
          ContextBindingPair(name, value)
        }
      ).toByteString()
    }.mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    val hardwareSignature = catchingResult {
      signatureUtils.encodeSignatureToDer(device.signature.toByteString().toByteArray()).hex()
    }.getOrElse { return Err(ChangeCommitmentRegistrationError.Mismatch) }
    val validSignature = signatureVerifier.verifyEcdsaResult(payload, hardwareSignature, request.hardwareAuthKey.pubKey)
      .getOrElse { return Err(ChangeCommitmentRegistrationError.Mismatch) }
    if (!validSignature) return Err(ChangeCommitmentRegistrationError.Mismatch)
    val appSignature = actionProofService.cosignPayload(
      action = Action.REGISTER_CHANGE_COMMITMENT,
      preBuiltBindings = bindings,
      appAuthKey = request.appAuthKey
    ).mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    val header = actionProofService.createActionProofHeader(
      signatures = listOf(authorized.hardwareSignature, appSignature),
      nonce = authorizationRequest.nonce
    ).mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    return Ok(PrivilegedActionProof.HwSignedAction(header))
  }

  private suspend fun submitAndRefresh(
    request: ChangeCommitmentRegistrationRequest,
    proof: PrivilegedActionProof,
    expectedRoot: String,
    onProgress: (ChangeCommitmentRegistrationProgress) -> Unit,
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
    val keyset = request.spendingKeyset
    val keysetId = keyset.f8eSpendingKeyset.keysetId
    onProgress(ChangeCommitmentRegistrationProgress.Registering)
    val submitted = registerClient.register(
      f8eEnvironment = request.f8eEnvironment,
      fullAccountId = request.accountId,
      keysetId = keysetId,
      appAuthKey = request.appAuthKey,
      proof = proof,
      commitment = RegisterChangeCommitmentRequest(expectedRoot, request.window.rangeStart, request.window.rangeEnd, request.window.leafVersion)
    )
    // Reconcile even an ambiguous transport failure: the server may have committed the request.
    // Never automatically repeat W1's non-idempotent replacement after losing its response.
    onProgress(ChangeCommitmentRegistrationProgress.RefreshingMetadata)
    val refreshed = refreshLocked(request.accountId, request.f8eEnvironment, keyset)
      .getOrElse { return Err(it) }
    val active = refreshed.f8eSpendingKeyset.changeCommitment
    if (active.matchesRegistration(expectedRoot, request.window)) return Ok(refreshed)
    return if (submitted.isOk) {
      Err(ChangeCommitmentRegistrationError.Superseded(refreshed))
    } else {
      val error = submitted.error
      if (error is HttpError.ClientError && error.response.status.value in listOf(401, 403)) {
        // A new operation obtains fresh tokens and asks for a new approval; no signature retry.
        authTokensService.refreshAccessTokenWithApp(request.f8eEnvironment, request.accountId, AuthTokenScope.Global)
        Err(ChangeCommitmentRegistrationError.AuthorizationExpired)
      } else if (active != null) {
        // The verified GET is authoritative even when the POST response was lost.
        // Let callers retain this root instead of prompting for another replacement.
        Err(ChangeCommitmentRegistrationError.Superseded(refreshed))
      } else {
        Err(ChangeCommitmentRegistrationError.NetworkFailure(error))
      }
    }
  }

  override suspend fun refresh(
    accountId: FullAccountId,
    f8eEnvironment: F8eEnvironment,
    spendingKeyset: SpendingKeyset,
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
    if (!operation.tryLock()) return Err(ChangeCommitmentRegistrationError.Busy)
    return try {
      refreshLocked(accountId, f8eEnvironment, spendingKeyset)
    } finally {
      operation.unlock()
    }
  }

  private suspend fun refreshLocked(
    accountId: FullAccountId,
    f8eEnvironment: F8eEnvironment,
    spendingKeyset: SpendingKeyset,
  ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
    changeCommitmentService.clearChangeCommitmentCache()
    if (spendingKeyset.f8eSpendingKeyset.privateWalletRootXpub == null) {
      return Err(ChangeCommitmentRegistrationError.InvalidRequest)
    }
    val response = listKeysetsClient.listKeysets(f8eEnvironment, accountId)
      .mapError { ChangeCommitmentRegistrationError.NetworkFailure(it) }.getOrElse { return Err(it) }
    // Historical keysets remain listed for recovery, but cannot enroll this wallet for Mobile Pay.
    if (response.activeKeysetId != spendingKeyset.f8eSpendingKeyset.keysetId) {
      return Err(ChangeCommitmentRegistrationError.Mismatch)
    }
    val remote = response.keysets.singleOrNull { it.keysetId == spendingKeyset.f8eSpendingKeyset.keysetId }
      as? PrivateMultisigRemoteKeyset ?: return Err(ChangeCommitmentRegistrationError.MissingKeyset)
    val appPublicKey = publicKeyUtils.extractPublicKey(spendingKeyset.appKey.key).result
      .mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    val hardwarePublicKey = publicKeyUtils.extractPublicKey(spendingKeyset.hardwareKey.key).result
      .mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    val serverRoot = spendingKeyset.f8eSpendingKeyset.privateWalletRootXpub
      ?: return Err(ChangeCommitmentRegistrationError.InvalidRequest)
    val serverPublicKey = publicKeyUtils.extractPublicKey(
      DescriptorPublicKey(DescriptorPublicKey.Origin("00000000", ""), serverRoot, "", DescriptorPublicKey.Wildcard.None)
    ).result.mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    val remoteNetwork = if (remote.networkType == "bitcoin-regtest") "REGTEST" else remote.networkType.uppercase()
    if (remoteNetwork != spendingKeyset.networkType.name) return Err(ChangeCommitmentRegistrationError.Mismatch)
    if (remote.appPublicKey != appPublicKey || remote.hardwarePublicKey != hardwarePublicKey ||
      remote.serverPublicKey != serverPublicKey
    ) return Err(ChangeCommitmentRegistrationError.Mismatch)
    remote.changeCommitment?.let { commitment ->
      val localRoot = root(
        spendingKeyset,
        ChangeCommitmentWindow(commitment.rangeStart, commitment.rangeEnd, commitment.leafVersion)
      ).getOrElse { return Err(it) }
      if (localRoot != commitment.root) {
        changeCommitmentService.clearChangeCommitmentCache()
        return Err(ChangeCommitmentRegistrationError.Mismatch)
      }
    }
    return Ok(remote.updateMetadata(spendingKeyset))
  }

  private suspend fun root(
    keyset: SpendingKeyset,
    window: ChangeCommitmentWindow,
  ): Result<String, ChangeCommitmentRegistrationError> {
    if (!window.isValid()) return Err(ChangeCommitmentRegistrationError.InvalidRequest)
    val serverRoot = keyset.f8eSpendingKeyset.privateWalletRootXpub
      ?: return Err(ChangeCommitmentRegistrationError.InvalidRequest)
    return withContext(Dispatchers.Default) {
      changeCommitmentService.changeCommitmentRoot(
        ChangeCommitmentKeyset(keyset.f8eSpendingKeyset.keysetId, keyset.appKey.key, serverRoot, keyset.hardwareKey.key),
        window
      ).result.mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }
    }
  }

  private suspend fun authorizationTokens(
    request: ChangeCommitmentRegistrationRequest,
  ): Result<AccountAuthTokens, ChangeCommitmentRegistrationError> {
    val stored = authTokensService.getTokens(request.accountId, AuthTokenScope.Global)
      .mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    // Refresh before authorizing, never splice a new bearer token onto an existing signature.
    val expiry = stored?.accessTokenExpiresAt
    return if (stored == null || expiry == null || expiry <= clock.now() + 30.seconds) {
      authTokensService.refreshAccessTokenWithApp(request.f8eEnvironment, request.accountId, AuthTokenScope.Global)
        .mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }
    } else {
      Ok(stored)
    }
  }

  private suspend fun authorizationStillCurrent(
    request: ChangeCommitmentRegistrationRequest,
    authorizedTokens: AccountAuthTokens,
  ): Result<Boolean, ChangeCommitmentRegistrationError> {
    val current = authTokensService.getTokens(request.accountId, AuthTokenScope.Global)
      .mapError { ChangeCommitmentRegistrationError.InternalFailure(it) }.getOrElse { return Err(it) }
    return Ok(
      current?.accessToken == authorizedTokens.accessToken &&
        authorizedTokens.accessTokenExpiresAt?.let { it > clock.now() + 10.seconds } == true
    )
  }
}
