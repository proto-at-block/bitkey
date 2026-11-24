package build.wallet.changecommitment

import bitkey.account.HardwareType
import bitkey.auth.AccessToken
import bitkey.auth.AccountAuthTokens
import bitkey.auth.AuthTokenScope
import bitkey.auth.RefreshToken
import bitkey.privilegedactions.ActionProofFfiProviderImpl
import bitkey.privilegedactions.ActionProofServiceImpl
import bitkey.verification.TxVerificationApproval
import build.wallet.account.AccountServiceFake
import build.wallet.auth.AppAuthKeyMessageSignerImpl
import build.wallet.auth.AuthTokensServiceFake
import build.wallet.bitcoin.AppPrivateKeyDaoFake
import build.wallet.bitcoin.BitcoinNetworkType.BITCOIN
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.keys.DescriptorPublicKey
import build.wallet.bitcoin.keys.ExtendedPrivateKey
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.bitkey.app.AppSpendingPrivateKey
import build.wallet.bitkey.app.AppSpendingPublicKey
import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.bitkey.hardware.HwAuthPublicKey
import build.wallet.bitkey.hardware.HwSpendingPublicKey
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.chaincode.delegation.ChaincodeDelegationTweakServiceImpl
import build.wallet.chaincode.delegation.ChangeCommitmentKeyset
import build.wallet.chaincode.delegation.ChangeCommitmentServiceImpl
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.chaincode.delegation.PsbtUtilsImpl
import build.wallet.chaincode.delegation.PublicKeyUtilsImpl
import build.wallet.coroutines.turbine.turbines
import build.wallet.crypto.PrivateKey
import build.wallet.crypto.PublicKey
import build.wallet.encrypt.MessageSignerImpl
import build.wallet.encrypt.Secp256k1KeyGeneratorImpl
import build.wallet.encrypt.Secp256k1PrivateKey
import build.wallet.encrypt.SignatureUtilsImpl
import build.wallet.encrypt.SignatureVerifierImpl
import build.wallet.encrypt.signResult
import build.wallet.encrypt.verifyEcdsaResult
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.actionproof.ActionProofFormatF8eClientFake
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentF8eClient
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentRequest
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentResponse
import build.wallet.f8e.mobilepay.MobilePayChangeCommitmentError
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClient
import build.wallet.f8e.mobilepay.SignTransactionsResult
import build.wallet.f8e.recovery.ListKeysetsF8eClient
import build.wallet.f8e.recovery.ListKeysetsResponse
import build.wallet.f8e.recovery.PrivateMultisigRemoteKeyset
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue
import build.wallet.feature.flags.ChangeCommitmentEnrollmentFeatureFlag
import build.wallet.feature.flags.ChangeCommitmentWindowSizeFeatureFlag
import build.wallet.keybox.KeyboxDaoMock
import build.wallet.ktor.result.HttpError
import build.wallet.ktor.result.NetworkingError
import build.wallet.money.BitcoinMoney
import build.wallet.testing.shouldBeOk
import build.wallet.time.ClockFake
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import okio.ByteString
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import uniffi.actionproof.Action
import uniffi.actionproof.ContextBindingPair
import kotlin.time.Duration.Companion.minutes

/**
 * Host integration of the real registration, SAP signing, tweak/proof FFI, and send services.
 * HTTP, secure storage, and the physical device are in-memory boundaries. This is not live
 * server co-signing, BDK transaction construction, or W1/W3 firmware acceptance evidence.
 */
class ChangeCommitmentSigningIntegrationTests : FunSpec({
  val fixtureRoot = "8aea877311e017a3ea818b52c1cce0fdda97ef58240a90c03042a2f902315575"
  val appDpub = DescriptorPublicKey("[01010101/84'/0'/0']xpub6D2Ghf9ptWKkFYA5SJb9s1YuPion5W75n4Pd2GvTeAX595XqEktwGpBEL9UK38cQvioxW3KWzhXqMMhjCi4K3eo9kXWfZEXjPRZt5npou4j/*")
  val hwDpub = DescriptorPublicKey("[02020202/84'/0'/0']xpub6CFtfy4QXsEUW5CtgE7mZe1Lvs15Yw7ctjdyaDRy89JdhtyM1wFf8uY2BdyJ3JmAFfrHdw77hEit1ebVXxB2dytGAvq9mmQJ2c83G1q8P7A/*")
  val serverRoot = "xpub661MyMwAqRbcGFeMhhkrJL6Yj3YKQFNZQSM2BAvoMmhdjNKBh43n5v3c4YT5dFtjkirfhqQHMd22br7cHAQXAV8cZdicedZJkNweja4WWBK"
  // Same deterministic seed [3; 32] and m/84h/0h/0h as the shared core fixture.
  val appDprv = ExtendedPrivateKey("[01010101/84h/0h/0h]xprv9z2vJ9cw48mT345cLH49VscAqgyHg3PEQqU2DtWr5pz6GHCghDagj1rkUtFv6w24wUHs2fUugrHRSLFRigQu2WwLymKaSvDA7VdkfVXMiU2/*", mnemonic = "deterministic fixture seed, not a wallet")
  val hwSecret = Secp256k1PrivateKey("01".repeat(32).decodeHex())
  val appAuthSecret = Secp256k1PrivateKey("02".repeat(32).decodeHex())
  val keyGenerator = Secp256k1KeyGeneratorImpl()
  val hwAuthKey = HwAuthPublicKey(keyGenerator.derivePublicKey(hwSecret))
  val appAuthKey = PublicKey<AppGlobalAuthKey>(keyGenerator.derivePublicKey(appAuthSecret).value)
  val keyset = PrivateSpendingKeysetMock.copy(
    networkType = BITCOIN,
    appKey = AppSpendingPublicKey(appDpub),
    hardwareKey = HwSpendingPublicKey(hwDpub),
    f8eSpendingKeyset = PrivateSpendingKeysetMock.f8eSpendingKeyset.copy(
      keysetId = "test-keyset", privateWalletRootXpub = serverRoot, changeCommitment = null
    )
  )
  val account = FullAccountMock.copy(keybox = FullAccountMock.keybox.copy(
    config = FullAccountMock.config.copy(bitcoinNetworkType = BITCOIN, hardwareType = HardwareType.W3),
    activeSpendingKeyset = keyset, keysets = listOf(keyset),
    activeAppKeyBundle = FullAccountMock.keybox.activeAppKeyBundle.copy(authKey = appAuthKey, spendingKey = keyset.appKey, networkType = BITCOIN),
    activeHwKeyBundle = FullAccountMock.keybox.activeHwKeyBundle.copy(authKey = hwAuthKey, spendingKey = keyset.hardwareKey, networkType = BITCOIN)
  ))
  val keys = ChangeCommitmentKeyset("test-keyset", appDpub, serverRoot, hwDpub)
  val clock = ClockFake()
  val psbtUtils = PsbtUtilsImpl()
  val commitments = ChangeCommitmentServiceImpl()
  val serverTree = ChangeCommitmentServiceImpl()
  val deviceTree = ChangeCommitmentServiceImpl()
  val publicKeys = PublicKeyUtilsImpl()
  val accounts = AccountServiceFake()
  val keyboxDao = KeyboxDaoMock(turbines::create, defaultActiveKeybox = account.keybox)
  val privateKeys = AppPrivateKeyDaoFake()
  val tokens = AuthTokensServiceFake()
  val flag = ChangeCommitmentWindowSizeFeatureFlag(FeatureFlagDaoFake())
  val signer = MessageSignerImpl()
  val signatures = SignatureUtilsImpl()
  val verifier = SignatureVerifierImpl()
  val actionFfi = ActionProofFfiProviderImpl()
  val actionProofs = ActionProofServiceImpl(
    accounts, tokens, actionFfi, ActionProofFormatF8eClientFake(),
    AppAuthKeyMessageSignerImpl(privateKeys, signer), signatures
  )
  var remote: ChangeCommitment? = null
  var remoteActiveKeysetId = keyset.f8eSpendingKeyset.keysetId
  var replacementAfterRegistration: ChangeCommitment? = null
  var registrationResponseLost = false
  var authorizationCount = 0
  var refreshCount = 0
  val registrations = mutableListOf<Pair<RegisterChangeCommitmentRequest, PrivilegedActionProof>>()
  val submissions = mutableListOf<Pair<Psbt, TxVerificationApproval?>>()
  val hardwarePayloads = mutableListOf<ByteString>()
  var onSubmit: suspend (Psbt) -> Result<Psbt, Error> = { Ok(it) }
  val remoteKeys = PrivateMultisigRemoteKeyset(
    keysetId = "test-keyset", networkType = "bitcoin",
    appPublicKey = publicKeys.extractPublicKey(appDpub).result.shouldBeOk(),
    hardwarePublicKey = publicKeys.extractPublicKey(hwDpub).result.shouldBeOk(),
    serverPublicKey = publicKeys.extractPublicKey(DescriptorPublicKey(
      DescriptorPublicKey.Origin("00000000", ""), serverRoot, "", DescriptorPublicKey.Wildcard.None
    )).result.shouldBeOk()
  )
  val listClient = object : ListKeysetsF8eClient {
    override suspend fun listKeysets(f8eEnvironment: F8eEnvironment, fullAccountId: FullAccountId) =
      Ok(ListKeysetsResponse(
        listOf(remoteKeys.copy(changeCommitment = remote)) +
          if (remoteActiveKeysetId == remoteKeys.keysetId) emptyList()
          else listOf(remoteKeys.copy(keysetId = remoteActiveKeysetId)),
        null, emptyList(), remoteActiveKeysetId
      ))
        .also { refreshCount++ }
  }
  val registerClient = object : RegisterChangeCommitmentF8eClient {
    override suspend fun register(
      f8eEnvironment: F8eEnvironment,
      fullAccountId: FullAccountId,
      keysetId: String,
      appAuthKey: PublicKey<AppGlobalAuthKey>,
      proof: PrivilegedActionProof,
      commitment: RegisterChangeCommitmentRequest,
    ): Result<RegisterChangeCommitmentResponse, NetworkingError> {
      registrations += commitment to proof
      val registered = ChangeCommitment(commitment.root, commitment.rangeStart, commitment.rangeEnd, commitment.leafVersion, clock.now())
      remote = replacementAfterRegistration ?: registered
      return if (registrationResponseLost) Err(HttpError.NetworkError(IllegalStateException("response lost after acceptance")))
      else Ok(RegisterChangeCommitmentResponse(registered))
    }
  }
  val registration = ChangeCommitmentRegistrationServiceImpl(
    commitments, publicKeys, tokens, actionProofs, actionFfi, registerClient, listClient, clock, verifier, signatures
  )
  val enrollmentFlag = ChangeCommitmentEnrollmentFeatureFlag(FeatureFlagDaoFake())
  val enrollment = ChangeCommitmentEnrollmentServiceImpl(accounts, keyboxDao, registration, enrollmentFlag, flag)
  val signingClient = object : MobilePaySigningF8eClient {
    override suspend fun signWithSpecificKeyset(
      f8eEnvironment: F8eEnvironment,
      fullAccountId: FullAccountId,
      keysetId: String,
      psbt: Psbt,
      grant: TxVerificationApproval?,
    ): Result<Psbt, Error> {
      keysetId.shouldBe("test-keyset")
      submissions += psbt to grant
      return onSubmit(psbt)
    }

    override suspend fun signTransactions(
      f8eEnvironment: F8eEnvironment,
      fullAccountId: FullAccountId,
      keysetId: String,
      psbts: List<Psbt>,
    ): Result<List<SignTransactionsResult>, Error> = error("Not used.")
  }
  val service = ChangeCommitmentSigningServiceImpl(
    accounts, keyboxDao, privateKeys, registration,
    ChaincodeDelegationTweakServiceImpl(psbtUtils, commitments, privateKeys, keyboxDao), commitments, signingClient, flag,
    BitcoinWalletServiceFake()
  )
  fun resource(name: String) = requireNotNull(javaClass.getResourceAsStream("/$name"))
    .bufferedReader().use { it.readText().trim() }
  val fixture = Psbt(
    id = "selected-transaction", base64 = resource("change-commitment-input.psbt"),
    fee = Fee(BitcoinMoney.sats(100)), vsize = 123, numOfInputs = 1, amountSats = 5000u
  )
  val grant = TxVerificationApproval(1, hwAuthKey.pubKey.value, "approved-transaction", "grant-signature", listOf("grant-chain"))
  fun metadata(start: Long = 7, end: Long = 12): ChangeCommitment {
    val window = ChangeCommitmentWindow(start, end, 1)
    return ChangeCommitment(serverTree.changeCommitmentRoot(keys, window).result.shouldBeOk(), start, end, 1, clock.now())
  }
  val authorize = ChangeCommitmentAuthorizer { request ->
    authorizationCount++
    if (request.registration.hardwareType == HardwareType.W1) {
      Ok(ChangeCommitmentAuthorization(request, signer.signResult(request.accessToken.raw.encodeUtf8(), hwSecret).shouldBeOk()))
    } else {
      val window = request.registration.window
      val root = deviceTree.changeCommitmentRoot(keys, window).result.shouldBeOk()
      val payload = actionFfi.buildPayload(Action.REGISTER_CHANGE_COMMITMENT, null, listOf(
        ContextBindingPair("eid", "test-keyset"), ContextBindingPair("lv", "1"),
        ContextBindingPair("n", request.nonce), ContextBindingPair("range", "${window.rangeStart}..${window.rangeEnd}"),
        ContextBindingPair("root", root), ContextBindingPair("tb", request.tokenBinding)
      )).map { it.toByte() }.toByteArray().toByteString()
      hardwarePayloads += payload
      val der = signer.signResult(payload, hwSecret).shouldBeOk()
      val compact = signatures.decodeSignatureFromDer(der.decodeHex()).toByteString()
      Ok(ChangeCommitmentAuthorization(request, compact.hex(), ChangeCommitmentDeviceResult(
        root.decodeHex().toByteArray().map { it.toUByte() }, window.rangeStart.toUInt(), window.rangeEnd.toUInt(),
        compact.toByteArray().map { it.toUByte() }
      )))
    }
  }
  fun assertPreserved(original: Psbt, submitted: Psbt) {
    submitted.copy(base64 = original.base64).shouldBe(original)
    val before = CommitmentPsbtFixture.parse(original.base64)
    val after = CommitmentPsbtFixture.parse(submitted.base64)
    after.globals.shouldBe(before.globals)
    after.inputs.shouldBe(before.inputs)
    after.outputs.map { it - CommitmentPsbtFixture.proofKey }
      .shouldBe(before.outputs.map { it - CommitmentPsbtFixture.proofKey })
  }

  beforeTest {
    commitments.clearChangeCommitmentCache()
    serverTree.clearChangeCommitmentCache()
    deviceTree.clearChangeCommitmentCache()
    clock.reset()
    tokens.reset()
    privateKeys.reset()
    keyboxDao.reset()
    accounts.reset()
    accounts.setActiveAccount(account)
    privateKeys.appSpendingKeys[keyset.appKey] = AppSpendingPrivateKey(appDprv)
    privateKeys.storeAsymmetricPrivateKey(appAuthKey, PrivateKey<AppGlobalAuthKey>(appAuthSecret.bytes)).shouldBeOk()
    tokens.setTokens(account.accountId, AccountAuthTokens(AccessToken("bound-access-token"), RefreshToken("refresh"), clock.now() + 5.minutes), AuthTokenScope.Global)
    flag.setFlagValue(FeatureFlagValue.DoubleFlag(5.0))
    remote = null
    remoteActiveKeysetId = keyset.f8eSpendingKeyset.keysetId
    enrollmentFlag.setFlagValue(FeatureFlagValue.BooleanFlag(true))
    replacementAfterRegistration = null
    registrationResponseLost = false
    authorizationCount = 0
    refreshCount = 0
    registrations.clear()
    submissions.clear()
    hardwarePayloads.clear()
    onSubmit = { psbt -> Ok(psbt) }
  }

  for (hasCommitment in listOf(false, true)) {
    test("enrollment rejects a server-inactive keyset with commitment present $hasCommitment before hardware or persistence") {
      remoteActiveKeysetId = "other-active-keyset"
      remote = if (hasCommitment) metadata(0, 5) else null
      enrollment.enroll(authorize).getError().shouldBe(ChangeCommitmentRegistrationError.Mismatch)
      authorizationCount.shouldBe(0)
      registrations.size.shouldBe(0)
      keyboxDao.activeKeybox.value.shouldBeOk().shouldBe(account.keybox)
    }
  }

  test("enrollment does not persist success if the server switches active keysets during hardware confirmation") {
    enrollment.enroll(authorize = { request ->
      authorize.authorize(request).also { remoteActiveKeysetId = "other-active-keyset" }
    }).getError().shouldBe(ChangeCommitmentRegistrationError.Mismatch)
    authorizationCount.shouldBe(1)
    registrations.size.shouldBe(1)
    keyboxDao.activeKeybox.value.shouldBeOk().shouldBe(account.keybox)
  }

  test("enrollment persists the commitment when the server active keyset matches") {
    enrollment.enroll(authorize).shouldBeOk()
    authorizationCount.shouldBe(1)
    registrations.size.shouldBe(1)
    keyboxDao.activeKeybox.value.shouldBeOk()?.activeSpendingKeyset?.f8eSpendingKeyset?.changeCommitment
      .shouldBe(remote)
  }

  for (hardware in listOf(HardwareType.W1, HardwareType.W3)) {
    test("$hardware registration reaches signing with the shared native root and exact proof bytes") {
      val current = account.copy(keybox = account.keybox.copy(config = account.config.copy(hardwareType = hardware)))
      accounts.setActiveAccount(current)
      keyboxDao.saveKeyboxAsActive(current.keybox).shouldBeOk()
      val signed = service.sign(current, fixture, grant, authorize).shouldBeOk()
      signed.base64.shouldBe(resource("change-commitment-proved.psbt"))
      registrations.single().first.root.shouldBe(fixtureRoot)
      registrations.single().first.rangeStart.shouldBe(7L)
      registrations.single().first.rangeEnd.shouldBe(12L)
      authorizationCount.shouldBe(1)
      submissions.single().second.shouldBe(grant)
      assertPreserved(fixture, signed)
      if (hardware == HardwareType.W3) {
        val proof = registrations.single().second.shouldBeInstanceOf<PrivilegedActionProof.HwSignedAction>()
        val payload = hardwarePayloads.single()
        verifier.verifyEcdsaResult(payload, signatures.encodeSignatureToDer(proof.actionProof.signatures[0].decodeHex().toByteArray()).hex(), hwAuthKey.pubKey).shouldBeOk(true)
        verifier.verifyEcdsaResult(payload, signatures.encodeSignatureToDer(proof.actionProof.signatures[1].decodeHex().toByteArray()).hex(), keyGenerator.derivePublicKey(appAuthSecret)).shouldBeOk(true)
      } else {
        val proof = registrations.single().second.shouldBeInstanceOf<PrivilegedActionProof.HwKeyProof>()
        proof.hwFactorProofOfPossession.accessToken.shouldBe("bound-access-token")
        verifier.verifyEcdsaResult("bound-access-token".encodeUtf8(), proof.hwFactorProofOfPossession.hwSignedToken, hwAuthKey.pubKey).shouldBeOk(true)
      }
    }
  }

  test("restoration and cache loss preserve existing input signatures with N zero and no tap") {
    remote = metadata()
    flag.setFlagValue(FeatureFlagValue.DoubleFlag(0.0))
    // A syntactically valid opaque existing partial signature, not a claim of spend validity.
    val partialSignature = signer.signResult("existing-partial-signature".encodeUtf8(), appAuthSecret).shouldBeOk().decodeHex()
    val signedInput = fixture.copy(base64 = CommitmentPsbtFixture.parse(fixture.base64)
      .withInputSignature(keyGenerator.derivePublicKey(appAuthSecret).value.decodeHex(),
        (partialSignature.toByteArray() + byteArrayOf(1)).toByteString()).serialize())
    val first = service.sign(account, signedInput, grant, null).shouldBeOk()
    commitments.clearChangeCommitmentCache()
    val second = service.sign(account, signedInput, grant, null).shouldBeOk()
    second.shouldBe(first)
    keyboxDao.activeKeybox.value.shouldBeOk()?.activeSpendingKeyset?.f8eSpendingKeyset?.changeCommitment.shouldBe(remote)
    assertPreserved(signedInput, first)
    registrations.size.shouldBe(0)
    authorizationCount.shouldBe(0)
    submissions.map { it.second }.shouldBe(listOf(grant, grant))
  }

  test("dormant-path rejection restores a registered root with N zero and one remaining logical signing attempt") {
    remote = metadata()
    flag.setFlagValue(FeatureFlagValue.DoubleFlag(0.0))
    onSubmit = {
      if (submissions.size == 1) Err(MobilePayChangeCommitmentError.CommitmentRequired)
      else Ok(it)
    }
    service.signWithoutCommitment(account, fixture, grant).shouldBeOk().base64
      .shouldBe(resource("change-commitment-proved.psbt"))
    submissions.size.shouldBe(2)
    submissions.map { it.second }.shouldBe(listOf(grant, grant))
    registrations.size.shouldBe(0)
    authorizationCount.shouldBe(0)
  }

  test("dormant-path retry does not turn another proof rejection into a third logical signing attempt") {
    remote = metadata()
    onSubmit = { Err(MobilePayChangeCommitmentError.InvalidProof(7, 12)) }
    service.signWithoutCommitment(account, fixture, grant).getError()
      .shouldBe(MobilePayChangeCommitmentError.InvalidProof(7, 12))
    submissions.size.shouldBe(2)
    refreshCount.shouldBe(1)
    registrations.size.shouldBe(0)
  }

  test("dormant-path restore with no server root never enrolls even when N is configured") {
    onSubmit = { Err(MobilePayChangeCommitmentError.CommitmentRequired) }
    service.signWithoutCommitment(account, fixture, grant).getError()
      .shouldBe(ChangeCommitmentSigningError.HardwareRequired)
    submissions.size.shouldBe(1)
    registrations.size.shouldBe(0)
    authorizationCount.shouldBe(0)
  }

  test("root replacement between refresh and signing rebuilds proofs for the same transaction and grant") {
    remote = metadata()
    val replacement = metadata(6, 12)
    flag.setFlagValue(FeatureFlagValue.DoubleFlag(0.0))
    onSubmit = {
      if (submissions.size == 1) {
        remote = replacement
        Err(MobilePayChangeCommitmentError.InvalidProof(6, 12))
      } else Ok(it)
    }
    val signed = service.sign(account, fixture, grant, null).shouldBeOk()
    submissions.size.shouldBe(2)
    submissions[0].first.base64.shouldNotBe(submissions[1].first.base64)
    submissions.forEach { (psbt, approval) -> assertPreserved(fixture, psbt); approval.shouldBe(grant) }
    signed.shouldBe(submissions.last().first)
    registrations.size.shouldBe(0)
    authorizationCount.shouldBe(0)
  }

  for ((start, end) in listOf(8L to 13L, 2L to 7L)) {
    test("selected output below or at excluded boundary of $start to $end renews once without reallocating") {
      remote = metadata(start, end)
      service.sign(account, fixture, grant, authorize).shouldBeOk().base64
        .shouldBe(resource("change-commitment-proved.psbt"))
      authorizationCount.shouldBe(1)
      registrations.size.shouldBe(1)
      assertPreserved(fixture, submissions.single().first)
    }
  }

  test("cached registration success is reconciled with a newer covering root before signing") {
    replacementAfterRegistration = metadata(6, 12)
    val signed = service.sign(account, fixture, grant, authorize).shouldBeOk()
    remote.shouldBe(replacementAfterRegistration)
    registrations.single().first.root.shouldBe(fixtureRoot)
    signed.base64.shouldNotBe(resource("change-commitment-proved.psbt"))
    assertPreserved(fixture, signed)
    authorizationCount.shouldBe(1)
    submissions.size.shouldBe(1)
  }

  test("lost W1 registration response restores metadata without repeating authorization or POST") {
    val w1 = account.copy(keybox = account.keybox.copy(config = account.config.copy(hardwareType = HardwareType.W1)))
    accounts.setActiveAccount(w1)
    keyboxDao.saveKeyboxAsActive(w1.keybox).shouldBeOk()
    registrationResponseLost = true
    service.sign(w1, fixture, grant, authorize).shouldBeOk().base64.shouldBe(resource("change-commitment-proved.psbt"))
    authorizationCount.shouldBe(1)
    registrations.size.shouldBe(1)
  }

  test("reconstructed fee bump retains its selected reordered outputs and gets matching native proofs") {
    remote = metadata()
    val prior = service.sign(account, fixture, grant, null).shouldBeOk()
    val bump = fixture.copy(base64 = CommitmentPsbtFixture.parse(prior.base64).reorderedWithFeeBump().serialize())
    val bumpedGrant = grant.copy(commitment = "approved-bump")
    val signed = service.sign(account, bump, bumpedGrant, null).shouldBeOk()
    assertPreserved(bump, signed)
    val originalProofs = CommitmentPsbtFixture.parse(prior.base64).outputs.map { it.getValue(CommitmentPsbtFixture.proofKey) }
    CommitmentPsbtFixture.parse(signed.base64).outputs.map { it.getValue(CommitmentPsbtFixture.proofKey) }
      .shouldBe(originalProofs.reversed())
    submissions.last().second.shouldBe(bumpedGrant)
    authorizationCount.shouldBe(0)
  }

  test("ceiling rejection after metadata refresh is terminal and cannot start registration") {
    remote = metadata()
    onSubmit = {
      if (submissions.size == 1) Err(MobilePayChangeCommitmentError.InvalidProof(7, 12))
      else Err(MobilePayChangeCommitmentError.IndexLimitExceeded)
    }
    service.sign(account, fixture, grant, authorize).getError().shouldBe(MobilePayChangeCommitmentError.IndexLimitExceeded)
    submissions.size.shouldBe(2)
    refreshCount.shouldBe(2)
    registrations.size.shouldBe(0)
    authorizationCount.shouldBe(0)
  }

  test("zero N stops missing registration before hardware or signing but does not prevent restoration") {
    flag.setFlagValue(FeatureFlagValue.DoubleFlag(0.0))
    service.sign(account, fixture, grant, authorize).getError().shouldBe(ChangeCommitmentEnrollmentError.ConfigurationUnavailable)
    authorizationCount.shouldBe(0)
    registrations.size.shouldBe(0)
    submissions.size.shouldBe(0)
    remote = metadata()
    service.sign(account, fixture, grant, null).shouldBeOk()
  }

  test("hardware cancellation leaves no registration or sign request and an explicit retry succeeds") {
    service.sign(account, fixture, grant) { Err(ChangeCommitmentRegistrationError.Cancelled) }
      .getError().shouldBe(ChangeCommitmentRegistrationError.Cancelled)
    registrations.size.shouldBe(0)
    submissions.size.shouldBe(0)
    service.sign(account, fixture, grant, authorize).shouldBeOk()
    registrations.size.shouldBe(1)
  }

  test("a real W3 signature over another payload cannot register the otherwise correct native root") {
    service.sign(account, fixture, grant) { request ->
      val valid = authorize.authorize(request).shouldBeOk()
      val wrongSignature = signatures.decodeSignatureFromDer(
        signer.signResult("different authorization context".encodeUtf8(), hwSecret).shouldBeOk().decodeHex()
      ).toByteString()
      Ok(ChangeCommitmentAuthorization(request, wrongSignature.hex(),
        requireNotNull(valid.deviceCommitment).copy(signature = wrongSignature.toByteArray().map { it.toUByte() })))
    }.getError().shouldBe(ChangeCommitmentRegistrationError.Mismatch)
    registrations.size.shouldBe(0)
    submissions.size.shouldBe(0)
  }

  test("metadata with a root for different key material fails before registration or signing") {
    remote = metadata().copy(root = "00".repeat(32))
    service.sign(account, fixture, grant, authorize).getError().shouldBe(ChangeCommitmentRegistrationError.Mismatch)
    authorizationCount.shouldBe(0)
    registrations.size.shouldBe(0)
    submissions.size.shouldBe(0)
  }
})
