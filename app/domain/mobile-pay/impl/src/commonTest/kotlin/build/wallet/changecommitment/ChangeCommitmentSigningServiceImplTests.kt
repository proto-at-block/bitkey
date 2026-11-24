package build.wallet.changecommitment

import bitkey.auth.AccessToken
import bitkey.verification.FakeTxVerificationApproval
import bitkey.verification.TxVerificationApproval
import build.wallet.account.AccountServiceFake
import build.wallet.bitcoin.AppPrivateKeyDaoFake
import build.wallet.bitcoin.keys.ExtendedPrivateKey
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitkey.account.FullAccount
import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.bitkey.keybox.PrivateAccountMock
import build.wallet.bitkey.keybox.withNewSpendingKeyset
import build.wallet.bitkey.spending.AppSpendingPrivateKeyMock
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.chaincode.delegation.*
import build.wallet.crypto.PublicKey
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.mobilepay.MobilePayChangeCommitmentError
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClient
import build.wallet.f8e.mobilepay.SignTransactionsResult
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.DoubleFlag
import build.wallet.feature.flags.ChangeCommitmentWindowSizeFeatureFlag
import build.wallet.keybox.KeyboxDaoMock
import com.github.michaelbull.result.*
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.Instant

class ChangeCommitmentSigningServiceImplTests : FunSpec({
  val account = PrivateAccountMock
  val original = account.keybox.activeSpendingKeyset
  val accounts = AccountServiceFake()
  val dao = KeyboxDaoMock(turbines::create)
  val privateKeys = AppPrivateKeyDaoFake()
  val utils = ChangeCommitmentServiceFake()
  val tweakFake = ChaincodeDelegationTweakServiceFake()
  val proofStates = mutableListOf<ChangeCommitmentState?>()
  val proofPsbts = mutableListOf<Psbt>()
  var proofAction: suspend () -> Unit = {}
  val tweaks = object : ChaincodeDelegationTweakService by tweakFake {
    override suspend fun psbtWithTweaksAndChangeProofs(
      psbt: Psbt,
      appSpendingPrivateKey: ExtendedPrivateKey,
      spendingKeyset: SpendingKeyset,
      commitment: ChangeCommitmentState?,
    ): Result<Psbt, ChaincodeDelegationError> {
      proofAction()
      proofStates += commitment
      proofPsbts += psbt
      return Ok(psbt.copy(base64 = psbt.base64 + " proof:" + commitment!!.root))
    }
  }
  fun registered(start: Long = 0, end: Long = 8, root: String = "ab".repeat(32)) = original.copy(
    f8eSpendingKeyset = original.f8eSpendingKeyset.copy(
      changeCommitment = ChangeCommitment(
        root, start, end, 1, Instant.parse("2026-10-08T00:00:00Z")
      )
    )
  )
  var remote = registered()
  var refreshCount = 0
  var authorizedCount = 0
  var refreshFailure: ChangeCommitmentRegistrationError? = null
  var registrationFailure: ChangeCommitmentRegistrationError? = null
  var refreshAction: suspend () -> Unit = {}
  var registerAction: suspend () -> Unit = {}
  val windows = mutableListOf<ChangeCommitmentWindow>()
  val registration = object : ChangeCommitmentRegistrationService {
    override suspend fun refresh(
      accountId: FullAccountId,
      f8eEnvironment: F8eEnvironment,
      spendingKeyset: SpendingKeyset,
    ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
      refreshCount++
      refreshAction()
      refreshFailure?.let { return Err(it) }
      return Ok(remote)
    }
    override suspend fun register(
      request: ChangeCommitmentRegistrationRequest,
      authorize: ChangeCommitmentAuthorizer,
      onProgress: (ChangeCommitmentRegistrationProgress) -> Unit,
    ): Result<SpendingKeyset, ChangeCommitmentRegistrationError> {
      windows += request.window
      val auth =
        ChangeCommitmentAuthorizationRequest(request, AccessToken("token"), "nonce", "binding")
      val result = authorize.authorize(auth)
      if (result.isErr) return Err(result.error)
      registerAction()
      registrationFailure?.let { return Err(it) }
      remote = registered(request.window.rangeStart, request.window.rangeEnd)
      return Ok(remote)
    }
  }
  val submitted = mutableListOf<Pair<Psbt, TxVerificationApproval?>>()
  var signAction: suspend () -> Result<Psbt, Error> = { Ok(PsbtMock) }
  val client = object : MobilePaySigningF8eClient {
    override suspend fun signWithSpecificKeyset(
      f8eEnvironment: F8eEnvironment,
      fullAccountId: FullAccountId,
      keysetId: String,
      psbt: Psbt,
      grant: TxVerificationApproval?,
    ): Result<Psbt, Error> {
      fullAccountId shouldBe account.accountId
      keysetId shouldBe original.f8eSpendingKeyset.keysetId
      submitted += psbt to grant
      return signAction()
    }

    override suspend fun signTransactions(
      f8eEnvironment: F8eEnvironment,
      fullAccountId: FullAccountId,
      keysetId: String,
      psbts: List<Psbt>,
    ): Result<List<SignTransactionsResult>, Error> = error("Not used.")
  }
  val flags = ChangeCommitmentWindowSizeFeatureFlag(FeatureFlagDaoFake())
  val spendingWallet = SpendingWalletMock(turbines::create)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val service = ChangeCommitmentSigningServiceImpl(
    accounts, dao, privateKeys, registration, tweaks, utils, client, flags, bitcoinWalletService
  )
  val approve = ChangeCommitmentAuthorizer {
    authorizedCount++
    Ok(ChangeCommitmentAuthorization(it, "signature"))
  }
  suspend fun sign(authorize: ChangeCommitmentAuthorizer? = approve) =
    service.sign(account, PsbtMock, FakeTxVerificationApproval, authorize)
  fun indices(vararg indices: Long) {
    utils.changeOutputIndicesResult =
      ChaincodeDelegationResult.Ok(ChangeCommitmentChangeOutputs(indices.toList()))
  }
  beforeTest {
    accounts.reset()
    accounts.setActiveAccount(account)
    dao.reset()
    dao.activeKeybox.value = Ok(account.keybox)
    privateKeys.reset()
    privateKeys.appSpendingKeys[original.appKey] = AppSpendingPrivateKeyMock
    utils.reset()
    tweakFake.reset()
    tweakFake.psbtWithTweaksResult = Ok(PsbtMock.copy(base64 = "final tweaks"))
    flags.setFlagValue(DoubleFlag(8.0))
    remote = registered()
    refreshCount = 0
    authorizedCount = 0
    windows.clear()
    proofStates.clear()
    proofAction = {}
    proofPsbts.clear()
    submitted.clear()
    refreshFailure = null
    registrationFailure = null
    refreshAction = {}
    registerAction = {}
    signAction = { Ok(PsbtMock) }
    indices(4)
    spendingWallet.reset()
    bitcoinWalletService.reset()
    bitcoinWalletService.spendingWallet.value = spendingWallet
  }
  test("covered local metadata avoids refresh and metadata writes") {
    val local = account.copy(keybox = account.keybox.withNewSpendingKeyset(registered()))
    accounts.setActiveAccount(local)
    // A write would fail its identity guard. No persistence is needed for unchanged metadata.
    dao.activeKeybox.value = Ok(null)
    dao.onboardingKeybox.value = Ok(null)
    refreshFailure = ChangeCommitmentRegistrationError.Busy
    service.sign(local, PsbtMock, FakeTxVerificationApproval, approve) shouldBe Ok(PsbtMock)
    refreshCount shouldBe 0
    authorizedCount shouldBe 0
    submitted.size shouldBe 1
    proofStates.single()!!.root shouldBe registered().f8eSpendingKeyset.changeCommitment!!.root
  }

  test("rejected local proof refreshes once and preserves PSBT and grant") {
    val local = account.copy(keybox = account.keybox.withNewSpendingKeyset(registered()))
    accounts.setActiveAccount(local)
    remote = registered(root = "cd".repeat(32))
    signAction = {
      if (submitted.size == 1) Err(MobilePayChangeCommitmentError.InvalidProof(0, 8))
      else Ok(PsbtMock)
    }
    service.sign(local, PsbtMock, FakeTxVerificationApproval, approve) shouldBe Ok(PsbtMock)
    refreshCount shouldBe 1
    proofStates.map { it!!.root } shouldBe listOf("ab".repeat(32), "cd".repeat(32))
    proofPsbts shouldBe listOf(PsbtMock, PsbtMock)
    submitted.map { it.second } shouldBe
      listOf(FakeTxVerificationApproval, FakeTxVerificationApproval)
    authorizedCount shouldBe 0
  }

  test("uncovered local root refreshes before an unnecessary hardware prompt") {
    val local = account.copy(keybox = account.keybox.withNewSpendingKeyset(registered(0, 4)))
    accounts.setActiveAccount(local)
    service.sign(local, PsbtMock, null, approve) shouldBe Ok(PsbtMock)
    refreshCount shouldBe 1
    authorizedCount shouldBe 0
    proofStates.single()!!.window shouldBe ChangeCommitmentWindow(0, 8, 1)
  }

  test("reactive retry refreshes even when local metadata covers the output") {
    val local = account.copy(keybox = account.keybox.withNewSpendingKeyset(registered()))
    accounts.setActiveAccount(local)
    remote = registered(root = "cd".repeat(32))
    signAction = {
      if (submitted.size == 1) Err(MobilePayChangeCommitmentError.CommitmentRequired)
      else Ok(PsbtMock)
    }
    service.signWithoutCommitment(local, PsbtMock, null) shouldBe Ok(PsbtMock)
    refreshCount shouldBe 1
    submitted.size shouldBe 2
    proofStates.single()!!.root shouldBe "cd".repeat(32)
  }

  listOf(
    ChangeCommitmentRegistrationError.NetworkFailure(Error("offline")),
    ChangeCommitmentRegistrationError.Busy,
    ChangeCommitmentRegistrationError.Mismatch
  ).forEach { failure ->
    test("refresh $failure stops before authorization persistence or signing") {
      refreshFailure = failure
      val before = dao.activeKeybox.value
      sign() shouldBe Err(failure)
      refreshCount shouldBe 1
      authorizedCount shouldBe 0
      windows shouldBe emptyList()
      proofStates shouldBe emptyList()
      submitted shouldBe emptyList()
      dao.activeKeybox.value shouldBe before
    }
  }

  test("metadata compare-and-set rejection stops before hardware or signing") {
    dao.activeKeybox.value = Ok(null)
    dao.onboardingKeybox.value = Ok(null)
    sign() shouldBe Err(ChangeCommitmentSigningError.AccountChanged)
    authorizedCount shouldBe 0
    proofStates shouldBe emptyList()
    submitted shouldBe emptyList()
    dao.activeKeybox.value shouldBe Ok(null)
  }

  listOf(true, false).forEach { covering ->
    test("superseded registration uses authoritative root only when covering=$covering") {
      remote = original
      val authoritative = if (covering) registered(root = "cd".repeat(32)) else registered(20, 28)
      registrationFailure = ChangeCommitmentRegistrationError.Superseded(authoritative)
      sign() shouldBe
        if (covering) Ok(PsbtMock) else Err(ChangeCommitmentSigningError.RetryExhausted)
      authorizedCount shouldBe 1
      windows.size shouldBe 1
      dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe authoritative
      if (covering) {
        proofStates.single()!!.root shouldBe "cd".repeat(32)
        submitted.size shouldBe 1
      } else {
        proofStates shouldBe emptyList()
        submitted shouldBe emptyList()
      }
    }
  }

  test("unknown server ceiling is terminal after one uncovered-output registration") {
    indices(99)
    signAction = { Err(MobilePayChangeCommitmentError.IndexLimitExceeded) }
    sign() shouldBe Err(MobilePayChangeCommitmentError.IndexLimitExceeded)
    authorizedCount shouldBe 1
    windows.size shouldBe 1
    refreshCount shouldBe 1
    submitted.size shouldBe 1
  }

  test("current account DB read error is preserved") {
    val failure = Error("database unavailable")
    accounts.accountState.value = Err(failure)
    sign() shouldBe Err(failure)
    refreshCount shouldBe 0
    submitted shouldBe emptyList()
  }

  test("proves the finalized selected output and preserves transaction and grant") {
    sign() shouldBe Ok(PsbtMock)
    utils.changeOutputIndicesCalls.single().base64 shouldBe "final tweaks"
    proofPsbts shouldBe listOf(PsbtMock)
    submitted.single().first shouldBe PsbtMock.copy(
      base64 = PsbtMock.base64 + " proof:" + remote.f8eSpendingKeyset.changeCommitment!!.root
    )
    submitted.single().second shouldBe FakeTxVerificationApproval
    authorizedCount shouldBe 0
  }
  test("missing local metadata restores authoritative registration without hardware") {
    sign(null) shouldBe Ok(PsbtMock)
    dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe remote
    windows.size shouldBe 0
  }
  test("missing authoritative metadata enrolls once covering an already used wallet") {
    remote = original
    indices(18)
    sign() shouldBe Ok(PsbtMock)
    windows.single() shouldBe ChangeCommitmentWindow(14, 22, 1)
    authorizedCount shouldBe 1
  }
  test("missing root with zero change outputs still requires enrollment") {
    remote = original
    indices()
    sign() shouldBe Ok(PsbtMock)
    windows.single() shouldBe ChangeCommitmentWindow(0, 8, 1)
  }
  listOf(4L, 11L).forEach { index ->
    test("index $index inside the half-open range needs no renewal") {
      remote = registered(4, 12)
      indices(index)
      sign() shouldBe Ok(PsbtMock)
      windows.size shouldBe 0
    }
  }
  listOf(3L, 12L).forEach { index ->
    test("actual index $index outside either boundary renews") {
      remote = registered(4, 12)
      indices(index)
      sign() shouldBe Ok(PsbtMock)
      windows.single().let { index >= it.rangeStart && index < it.rangeEnd } shouldBe true
    }
  }
  test("one replacement covers every actual output even in nonmonotonic order") {
    remote = registered(30, 38)
    indices(18, 13, 17)
    sign() shouldBe Ok(PsbtMock)
    windows.single() shouldBe ChangeCommitmentWindow(11, 19, 1)
  }
  test("boundary renewal retains overlap and leaves several future sends covered") {
    indices(8)
    sign() shouldBe Ok(PsbtMock)
    windows.single() shouldBe ChangeCommitmentWindow(4, 12, 1)
    for (next in 9L..11L) {
      indices(next)
      sign() shouldBe Ok(PsbtMock)
    }
    authorizedCount shouldBe 1
  }
  test("widely separated actual outputs fail before hardware instead of cycling roots") {
    indices(7, 15)
    sign() shouldBe Err(ChangeCommitmentSigningError.CoverageUnavailable)
    authorizedCount shouldBe 0
    submitted.size shouldBe 0
  }
  test("malformed actual output fails before metadata or hardware") {
    val failure = ChaincodeDelegationError.ChangeCommitmentInvalidOutput(null, "invalid")
    utils.changeOutputIndicesResult = ChaincodeDelegationResult.Err(failure)
    sign() shouldBe Err(failure)
    refreshCount shouldBe 0
    windows.size shouldBe 0
  }
  test("N zero does not prevent spending inside an existing window") {
    flags.setFlagValue(DoubleFlag(0.0))
    sign() shouldBe Ok(PsbtMock)
  }
  listOf(0.0, 1.5, Double.NaN, 4097.0).forEach { n ->
    test("invalid N $n blocks renewal before hardware") {
      flags.setFlagValue(DoubleFlag(n))
      indices(99)
      sign() shouldBe Err(ChangeCommitmentEnrollmentError.ConfigurationUnavailable)
      authorizedCount shouldBe 0
    }
  }
  test("no UI authorizer fails closed on missing coverage") {
    indices(99)
    sign(null) shouldBe Err(ChangeCommitmentSigningError.HardwareRequired)
    submitted.size shouldBe 0
  }
  test("hardware cancellation stops signing and registration") {
    indices(99)
    sign { Err(ChangeCommitmentRegistrationError.Cancelled) } shouldBe
      Err(ChangeCommitmentRegistrationError.Cancelled)
    submitted.size shouldBe 0
    remote shouldBe registered()
  }
  test("dormant path retry restores remote root without authorization") {
    signAction = {
      if (submitted.size == 1) Err(MobilePayChangeCommitmentError.CommitmentRequired)
      else Ok(PsbtMock)
    }
    service.signWithoutCommitment(account, PsbtMock, FakeTxVerificationApproval) shouldBe Ok(PsbtMock)
    submitted.size shouldBe 2
    submitted.map { it.second } shouldBe
      listOf(FakeTxVerificationApproval, FakeTxVerificationApproval)
    authorizedCount shouldBe 0
    dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe remote
  }
  test("dormant path retry never enrolls a missing server root") {
    remote = original
    signAction = { Err(MobilePayChangeCommitmentError.CommitmentRequired) }
    service.signWithoutCommitment(account, PsbtMock, null) shouldBe
      Err(ChangeCommitmentSigningError.HardwareRequired)
    submitted.size shouldBe 1
    windows.size shouldBe 0
  }
  test("dormant path retry cannot start a third logical signing attempt") {
    signAction = { Err(MobilePayChangeCommitmentError.InvalidProof(0, 8)) }
    service.signWithoutCommitment(account, PsbtMock, null) shouldBe
      Err(MobilePayChangeCommitmentError.InvalidProof(0, 8))
    submitted.size shouldBe 2
    refreshCount shouldBe 1
    windows.size shouldBe 0
  }
  test("stale root refresh rebuilds proofs without new hardware or transaction") {
    signAction = {
      if (submitted.size == 1) {
        remote = registered(root = "cd".repeat(32))
        Err(MobilePayChangeCommitmentError.InvalidProof(0, 8))
      } else Ok(PsbtMock)
    }
    sign() shouldBe Ok(PsbtMock)
    proofStates.map { it!!.root } shouldBe listOf("ab".repeat(32), "cd".repeat(32))
    proofPsbts shouldBe listOf(PsbtMock, PsbtMock)
    submitted.map { it.second } shouldBe
      listOf(FakeTxVerificationApproval, FakeTxVerificationApproval)
    windows.size shouldBe 0
  }
  test("server missing commitment refreshes and enrolls an existing enabled wallet") {
    signAction = {
      if (submitted.size == 1) {
        remote = original
        Err(MobilePayChangeCommitmentError.CommitmentRequired)
      } else Ok(PsbtMock)
    }
    sign() shouldBe Ok(PsbtMock)
    authorizedCount shouldBe 1
    submitted.size shouldBe 2
  }
  test("replacement on another device below selected output triggers one explicit renewal") {
    indices(7)
    signAction = {
      if (submitted.size == 1) {
        remote = registered(20, 28)
        Err(MobilePayChangeCommitmentError.InvalidProof(20, 28))
      } else Ok(PsbtMock)
    }
    sign() shouldBe Ok(PsbtMock)
    authorizedCount shouldBe 1
  }
  test("persistent invalid proof is bounded to two logical signing attempts") {
    signAction = { Err(MobilePayChangeCommitmentError.InvalidProof(0, 8)) }
    sign() shouldBe Err(MobilePayChangeCommitmentError.InvalidProof(0, 8))
    submitted.size shouldBe 2
    authorizedCount shouldBe 0
  }
  test("a second coverage replacement cannot cause another hardware prompt") {
    indices(18)
    signAction = {
      remote = registered(30, 38)
      Err(MobilePayChangeCommitmentError.InvalidProof(30, 38))
    }
    sign() shouldBe Err(ChangeCommitmentSigningError.RetryExhausted)
    authorizedCount shouldBe 1
    submitted.size shouldBe 1
  }
  listOf(
    MobilePayChangeCommitmentError.IndexLimitExceeded,
    MobilePayChangeCommitmentError.MalformedDetails("CHANGE_PROOF_INVALID"),
    Error("offline")
  ).forEach { failure ->
    test("terminal ${failure::class.simpleName} never refreshes or registers again") {
      // The client carries no M; even this covered index is sent to the authoritative server.
      remote = registered(9997, 10005)
      indices(10001)
      signAction = { Err(failure) }
      sign() shouldBe Err(failure)
      submitted.size shouldBe 1
      refreshCount shouldBe 1
      authorizedCount shouldBe 0
    }
  }
  test("account change during proof preparation stops before signing") {
    coroutineScope {
      val entered = CompletableDeferred<Unit>()
      val release = CompletableDeferred<Unit>()
      proofAction = { entered.complete(Unit); release.await() }
      val task = async { sign() }
      entered.await()
      accounts.setActiveAccount(account.copy(accountId = FullAccountId("other")))
      release.complete(Unit)
      task.await() shouldBe Err(ChangeCommitmentSigningError.AccountChanged)
      submitted shouldBe emptyList()
    }
  }
  test("account change during refresh stops before registration") {
    remote = original
    refreshAction = { accounts.setActiveAccount(account.copy(accountId = FullAccountId("other"))) }
    sign() shouldBe Err(ChangeCommitmentSigningError.AccountChanged)
    windows shouldBe emptyList()
    submitted shouldBe emptyList()
  }
  test("account change during registration prevents persisting metadata into another account") {
    remote = original
    val replacement = account.copy(accountId = FullAccountId("other"))
    registerAction = {
      accounts.setActiveAccount(replacement)
      dao.activeKeybox.value = Ok(replacement.keybox)
    }
    sign() shouldBe Err(ChangeCommitmentSigningError.AccountChanged)
    authorizedCount shouldBe 1
    submitted shouldBe emptyList()
    dao.activeKeybox.value shouldBe Ok(replacement.keybox)
  }
  test("caller cancellation cancels signing and releases the send lock") {
    coroutineScope {
      val entered = CompletableDeferred<Unit>()
      val cancelled = CompletableDeferred<Unit>()
      signAction = {
        entered.complete(Unit)
        try { awaitCancellation() } finally { cancelled.complete(Unit) }
      }
      val task = async { sign() }
      entered.await()
      task.cancelAndJoin()
      cancelled.await()
      signAction = { Ok(PsbtMock) }
      sign() shouldBe Ok(PsbtMock)
    }
  }
  listOf(
    "account replacement" to account.copy(accountId = FullAccountId("other")),
    "auth-key rotation" to account.copy(keybox = account.keybox.copy(
      activeAppKeyBundle = account.keybox.activeAppKeyBundle.copy(authKey = PublicKey("rotated"))
    ))
  ).forEach { (change, replacement) ->
    test("$change after submission preserves known signing success") {
      coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Psbt>()
        signAction = { entered.complete(Unit); Ok(response.await()) }
        val task = async { sign() }
        entered.await()
        accounts.setActiveAccount(replacement)
        dao.activeKeybox.value = Ok(replacement.keybox)
        val signed = PsbtMock.copy(base64 = "server signed original transaction")
        response.complete(signed)
        task.await() shouldBe Ok(signed)
        submitted.size shouldBe 1
        dao.activeKeybox.value.get() shouldBe replacement.keybox
      }
    }
    test("$change after a rejected submission prevents another attempt") {
      signAction = {
        accounts.setActiveAccount(replacement)
        Err(MobilePayChangeCommitmentError.InvalidProof(0, 8))
      }
      sign() shouldBe Err(ChangeCommitmentSigningError.AccountChanged)
      submitted.size shouldBe 1
      refreshCount shouldBe 1
      authorizedCount shouldBe 0
    }
  }
  test("each F8e request reserves the change of the PSBT it sends first") {
    val reservedWhenSubmitted = mutableListOf<List<Psbt>>()
    signAction = {
      reservedWhenSubmitted += spendingWallet.reservedChange.toList()
      if (reservedWhenSubmitted.size == 1) {
        Err(MobilePayChangeCommitmentError.CommitmentRequired)
      } else {
        Ok(PsbtMock)
      }
    }
    service.signWithoutCommitment(account, PsbtMock, FakeTxVerificationApproval) shouldBe Ok(PsbtMock)
    reservedWhenSubmitted shouldBe listOf(
      listOf(submitted[0].first),
      listOf(submitted[0].first, submitted[1].first)
    )
  }
  test("a failure before any F8e request reserves no change") {
    privateKeys.appSpendingKeys.clear()
    sign().isErr shouldBe true
    submitted shouldBe emptyList()
    spendingWallet.reservedChange shouldBe emptyList()
  }
  test("unproved first success does not refresh or construct proofs") {
    service.signWithoutCommitment(account, PsbtMock, FakeTxVerificationApproval) shouldBe Ok(PsbtMock)
    submitted.single() shouldBe (tweakFake.psbtWithTweaksResult.value to FakeTxVerificationApproval)
    refreshCount shouldBe 0
    proofStates shouldBe emptyList()
    windows shouldBe emptyList()
  }

  test("unproved first ceiling rejection is terminal without recovery") {
    signAction = { Err(MobilePayChangeCommitmentError.IndexLimitExceeded) }
    service.signWithoutCommitment(account, PsbtMock, null) shouldBe
      Err(MobilePayChangeCommitmentError.IndexLimitExceeded)
    submitted.size shouldBe 1
    refreshCount shouldBe 0
    proofStates shouldBe emptyList()
    windows shouldBe emptyList()
  }

  test("concurrent send does not queue another approval and cancellation releases lock") {
    coroutineScope {
      indices(99)
      val entered = CompletableDeferred<Unit>()
      val task = async { sign { entered.complete(Unit); awaitCancellation() } }
      entered.await()
      sign() shouldBe Err(ChangeCommitmentRegistrationError.Busy)
      task.cancelAndJoin()
      indices(4)
      sign() shouldBe Ok(PsbtMock)
    }
  }
  test("account changes before signing fail without submitting") {
    accounts.setActiveAccount(account.copy(accountId = FullAccountId("other")))
    sign() shouldBe Err(ChangeCommitmentSigningError.AccountChanged)
    submitted.size shouldBe 0
  }
  test("fee bump uses its actual PSBT outputs and keeps the rebuilt signed transaction") {
    val bumped = PsbtMock.copy(id = "bumped", base64 = "bump with app signature")
    indices(6)
    service.sign(account, bumped, FakeTxVerificationApproval, approve) shouldBe Ok(PsbtMock)
    proofPsbts.single() shouldBe bumped
    submitted.single().first.id shouldBe "bumped"
  }
})
