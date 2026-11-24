package build.wallet.f8e.changecommitment

import bitkey.auth.AuthTokenScope
import build.wallet.account.AccountServiceFake
import build.wallet.auth.AccountAuthTokensMock
import build.wallet.auth.AppAuthKeyMessageSignerMock
import build.wallet.auth.AuthTokensServiceFake
import build.wallet.auth.SignedAccessTokenCacheFake
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitkey.auth.AppGlobalAuthPublicKeyMock
import build.wallet.bitkey.f8e.FullAccountIdMock
import build.wallet.encrypt.WsmVerifierMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.F8eEnvironment.Development
import build.wallet.f8e.auth.ActionProof
import build.wallet.f8e.auth.HwFactorProofOfPossession
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.f8e.client.F8eHttpClient
import build.wallet.f8e.client.plugins.ActionProofPlugin
import build.wallet.f8e.client.plugins.BitkeyAuthProvider
import build.wallet.f8e.client.plugins.ProofOfPossessionPlugin
import build.wallet.f8e.mobilepay.MobilePayChangeCommitmentError
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClientImpl
import build.wallet.f8e.mobilepay.toChangeCommitmentError
import build.wallet.keybox.KeyboxDaoMock
import build.wallet.ktor.result.HttpError
import build.wallet.time.ClockFake
import build.wallet.f8e.mobilepay.MobilePaySpendingLimitF8eClientImpl
import build.wallet.limit.SpendingLimit
import build.wallet.money.FiatMoney
import build.wallet.platform.settings.Locale
import kotlinx.datetime.TimeZone
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrThrow
import io.kotest.assertions.json.shouldEqualJson
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.auth.Auth
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

class ChangeCommitmentContractTests : FunSpec({
  val root = "ab".repeat(32)
  val registration = """{"change_commitment":{"root":"$root","range_start":100,"range_end":1100,"leaf_version":1,"registered_at":"2026-10-05T00:00:00Z"},"max_change_index":10000}"""
  val headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
  val keybox = KeyboxDaoMock(turbines::create)

  listOf(false, true).forEach { w3 ->
    test("registration sends canonical body and ${if (w3) "W3 action proof" else "W1 dual proof"}") {
      val tokens = AuthTokensServiceFake()
      tokens.setTokens(FullAccountIdMock, AccountAuthTokensMock, AuthTokenScope.Global)
      val signer = AppAuthKeyMessageSignerMock()
      val actionProof = ActionProof(1, listOf("app-signature", "hardware-signature"), "01")
      val proof = if (w3) PrivilegedActionProof.HwSignedAction(actionProof) else
        PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession("hardware-pop", AccountAuthTokensMock.accessToken.raw))
      val http = HttpClient(MockEngine { request ->
        request.url.encodedPath shouldBe "/api/accounts/server-id/keysets/keyset-id/change-commitment"
        request.method.value shouldBe "POST"
        (request.body as TextContent).text shouldEqualJson
          """{"root":"$root","range_start":100,"range_end":1100,"leaf_version":1}"""
        request.headers[HttpHeaders.Authorization] shouldBe "Bearer access-token"
        request.headers["X-App-Signature"] shouldBe signer.result.getOrThrow()
        if (w3) {
          request.headers["Action-Proof"]!! shouldEqualJson
            """{"version":1,"signatures":["app-signature","hardware-signature"],"nonce":"01"}"""
          request.headers["X-Hw-Signature"] shouldBe null
        } else {
          request.headers["X-Hw-Signature"] shouldBe "hardware-pop"
          request.headers["Action-Proof"] shouldBe null
        }
        respond(registration, HttpStatusCode.OK, headers)
      }) {
        defaultRequest { url("https://example.test"); contentType(ContentType.Application.Json) }
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        install(ProofOfPossessionPlugin) {
          keyboxDao = keybox
          authTokensService = tokens
          appAuthKeyMessageSigner = signer
          signedAccessTokenCache = SignedAccessTokenCacheFake()
        }
        install(ActionProofPlugin)
        install(Auth) { providers.add(BitkeyAuthProvider(tokens, AccountServiceFake(), ClockFake())) }
      }
      try {
        val client = RegisterChangeCommitmentF8eClientImpl(ContractF8eClient(http))
        val response = client.register(Development, FullAccountIdMock, "keyset-id", AppGlobalAuthPublicKeyMock,
          proof, RegisterChangeCommitmentRequest(root, 100, 1100, 1)).getOrThrow()
        response.changeCommitment.root shouldBe root
      } finally {
        http.close()
      }
    }
  }

  val rejections = listOf(
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_INDEX_LIMIT_EXCEEDED"}]}""" to MobilePayChangeCommitmentError.IndexLimitExceeded,
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_INDEX_LIMIT_EXCEEDED","detail":"{\"futurePolicy\":\"unknown\"}"}]}""" to MobilePayChangeCommitmentError.IndexLimitExceeded,
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_COMMITMENT_REQUIRED"}]}""" to MobilePayChangeCommitmentError.CommitmentRequired,
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_PROOF_INVALID","detail":"{\"rangeStart\":900,\"rangeEnd\":1900}"}]}""" to MobilePayChangeCommitmentError.InvalidProof(900, 1900),
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_INDEX_LIMIT_EXCEEDED","detail":"{\"maxChangeIndex\":10000}"}]}""" to MobilePayChangeCommitmentError.IndexLimitExceeded,
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_INDEX_LIMIT_EXCEEDED","detail":"{\"maxChangeIndex\":0}"}]}""" to MobilePayChangeCommitmentError.IndexLimitExceeded,
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_PROOF_INVALID"}]}""" to MobilePayChangeCommitmentError.MalformedDetails("CHANGE_PROOF_INVALID"),
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_PROOF_INVALID","detail":"{\"rangeStart\":10,\"rangeEnd\":10}"}]}""" to MobilePayChangeCommitmentError.MalformedDetails("CHANGE_PROOF_INVALID"),
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_INDEX_LIMIT_EXCEEDED","detail":"not-json"}]}""" to MobilePayChangeCommitmentError.IndexLimitExceeded,
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_INDEX_LIMIT_EXCEEDED","detail":"{\"maxChangeIndex\":2147483648}"}]}""" to MobilePayChangeCommitmentError.IndexLimitExceeded
  )
  rejections.forEachIndexed { index, (body, expected) ->
    test("signing rejection fixture $index maps without a successful fallback") {
      val http = contractHttp(body, HttpStatusCode.BadRequest)
      try {
        MobilePaySigningF8eClientImpl(ContractF8eClient(http))
          .signWithSpecificKeyset(Development, FullAccountIdMock, "keyset-id", PsbtMock, null)
          .getError() shouldBe expected
      } finally { http.close() }
    }
  }

  listOf(
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"FUTURE_CODE"}]}""",
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"CHANGE_PROOF_INVALID","detail":{"rangeStart":0,"rangeEnd":100}}]}""",
    """{"errors":[]}"""
  ).forEachIndexed { index, body ->
    test("unknown or malformed envelope $index remains an HTTP error") {
      val http = contractHttp(body, HttpStatusCode.BadRequest)
      try {
        val original = HttpError.ClientError(http.get("/error"))
        original.toChangeCommitmentError() shouldBe original
      } finally { http.close() }
    }
  }

  test("enablement maps missing commitment without changing the spend limit") {
    val http = contractHttp(rejections.single { it.second == MobilePayChangeCommitmentError.CommitmentRequired }.first, HttpStatusCode.BadRequest)
    try {
      MobilePaySpendingLimitF8eClientImpl(ContractF8eClient(http), ClockFake())
        .setSpendingLimit(Development, FullAccountIdMock,
          SpendingLimit(true, FiatMoney.usd(100), TimeZone.UTC),
          PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession("hardware-pop")), Locale("en-US"))
        .getError() shouldBe MobilePayChangeCommitmentError.CommitmentRequired
    } finally { http.close() }
  }

  test("successful signing response remains compatible") {
    val http = contractHttp("""{"tx":"signed-psbt"}""", HttpStatusCode.OK)
    try {
      MobilePaySigningF8eClientImpl(ContractF8eClient(http))
        .signWithSpecificKeyset(Development, FullAccountIdMock, "keyset-id", PsbtMock, null)
        .getOrThrow().base64 shouldBe "signed-psbt"
    } finally { http.close() }
  }
})

internal fun contractHttp(body: String, status: HttpStatusCode) = HttpClient(MockEngine {
  respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
}) {
  defaultRequest { url("https://example.test"); contentType(ContentType.Application.Json) }
  install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
}

internal class ContractF8eClient(private val client: HttpClient) : F8eHttpClient {
  override val wsmVerifier = WsmVerifierMock()
  override suspend fun authenticated() = client
  override suspend fun unauthenticated() = client
}
