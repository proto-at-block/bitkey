package build.wallet.f8e.mobilepay

import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitkey.f8e.FullAccountIdMock
import build.wallet.f8e.F8eEnvironment.Development
import build.wallet.f8e.changecommitment.ContractF8eClient
import build.wallet.f8e.mobilepay.SignTransactionsResult.NotProcessed
import build.wallet.f8e.mobilepay.SignTransactionsResult.Rejected
import build.wallet.f8e.mobilepay.SignTransactionsResult.Signed
import build.wallet.ktor.result.HttpError
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrThrow
import io.kotest.assertions.json.shouldEqualJson
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

class SignTransactionsContractTests : FunSpec({
  val batchPath = "/api/accounts/server-id/keysets/keyset-id/sign-transactions"
  val singlePath = "/api/accounts/server-id/keysets/keyset-id/sign-transaction"
  val psbts = List(3) { PsbtMock.copy(id = "tx-$it", base64 = "psbt-$it") }

  val activeKeysetChanged =
    """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"ACTIVE_KEYSET_CHANGED","detail":"changed"}]}"""
  val pending = """
    {"privileged_action_instance":{"id":"action-id","privileged_action_type":"VERIFY_HARDWARE_SERIAL",
    "authorization_strategy":{"authorization_strategy_type":"OUT_OF_BAND"}}}
  """.trimIndent()

  /** Sends [page] through a client whose server answers each request with [answer]. */
  suspend fun sign(
    page: List<Psbt> = psbts,
    answer: (path: String, body: String) -> Pair<HttpStatusCode, String>,
  ): Result<List<SignTransactionsResult>, Error> {
    val http = HttpClient(MockEngine { request ->
      val (status, body) = answer(request.url.encodedPath, (request.body as TextContent).text)
      respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
    }) {
      defaultRequest { url("https://example.test"); contentType(ContentType.Application.Json) }
      install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
    }
    return try {
      MobilePaySigningF8eClientImpl(ContractF8eClient(http))
        .signTransactions(Development, FullAccountIdMock, "keyset-id", page)
    } finally {
      http.close()
    }
  }

  test("a page goes to the batch route and each result lands in PSBT order") {
    val results = sign { path, body ->
      path shouldBe batchPath
      body shouldEqualJson """{"psbts":["psbt-0","psbt-1","psbt-2"]}"""
      HttpStatusCode.OK to """
        {"results":[
          {"index":2,"status":"not_processed"},
          {"index":0,"status":"signed","txid":"tx-0","psbt":"signed-0"},
          {"index":1,"status":"rejected","error":"OUTPUTS_DONT_BELONG_TO_WALLET"}
        ]}
      """.trimIndent()
    }.getOrThrow()

    results shouldBe listOf(
      Signed(txid = "tx-0", psbt = psbts[0].copy(base64 = "signed-0")),
      Rejected(code = "OUTPUTS_DONT_BELONG_TO_WALLET"),
      NotProcessed
    )
  }

  test("a PSBT the server doesn't answer for is not processed") {
    sign { _, _ ->
      HttpStatusCode.OK to """{"results":[{"index":0,"status":"signed","txid":"tx-0","psbt":"signed-0"}]}"""
    }.getOrThrow().drop(1) shouldBe listOf(NotProcessed, NotProcessed)
  }

  test("a signed result without its PSBT fails the page") {
    sign { _, _ ->
      HttpStatusCode.OK to """{"results":[{"index":0,"status":"signed","txid":"tx-0"}]}"""
    }.getError().shouldBeInstanceOf<Error>()
  }

  test("a pending hardware serial check fails the page with its privileged action") {
    sign { _, _ -> HttpStatusCode.OK to pending }
      .getError()
      .shouldBeInstanceOf<HardwareVerificationRequiredError>()
      .privilegedActionInstance.id shouldBe "action-id"
  }

  test("a changed active keyset fails the page with a typed error") {
    sign { _, _ -> HttpStatusCode.Conflict to activeKeysetChanged }
      .getError() shouldBe ActiveKeysetChangedError
  }

  test("a server error on the batch route fails the page without falling back") {
    val paths = mutableListOf<String>()
    sign { path, _ ->
      paths += path
      HttpStatusCode.InternalServerError to "{}"
    }.getError().shouldBeInstanceOf<Error>().cause.shouldBeInstanceOf<HttpError.ServerError>()
    paths shouldBe listOf(batchPath)
  }

  listOf(
    HttpStatusCode.NotFound to "",
    HttpStatusCode.Forbidden to """{"errors":[{"category":"AUTHORIZATION_ERROR","code":"FORBIDDEN"}]}"""
  ).forEach { (status, body) ->
    test("a batch route answering $status falls back to the single route, where only a 451 is a rejection") {
      val results = sign { path, request ->
        when {
          path == batchPath -> status to body
          path != singlePath -> error("Unexpected path $path")
          "psbt-0" in request -> HttpStatusCode.OK to """{"tx":"signed-0"}"""
          "psbt-1" in request ->
            HttpStatusCode.BadRequest to """{"errors":[{"category":"INVALID_REQUEST_ERROR","code":"INVALID_REQUEST_ERROR"}]}"""
          else -> HttpStatusCode.InternalServerError to "{}"
        }
      }.getOrThrow()

      results shouldBe listOf(
        Signed(txid = "tx-0", psbt = psbts[0].copy(base64 = "signed-0")),
        NotProcessed,
        NotProcessed
      )
    }
  }

  test("a sanctions verdict on the single route rejects that PSBT, and the rest of the page is still signed") {
    val results = sign { path, request ->
      when {
        path == batchPath -> HttpStatusCode.NotFound to ""
        "psbt-1" in request -> HttpStatusCode(451, "Unavailable For Legal Reasons") to "{}"
        else -> HttpStatusCode.OK to """{"tx":"signed"}"""
      }
    }.getOrThrow()

    results shouldBe listOf(
      Signed(txid = "tx-0", psbt = psbts[0].copy(base64 = "signed")),
      Rejected(code = "SANCTIONED_ADDRESS"),
      Signed(txid = "tx-2", psbt = psbts[2].copy(base64 = "signed"))
    )
  }

  test("a changed active keyset on the single route fails the page with a typed error") {
    sign { path, _ ->
      if (path == batchPath) HttpStatusCode.NotFound to "" else HttpStatusCode.Conflict to activeKeysetChanged
    }.getError() shouldBe ActiveKeysetChangedError
  }

  test("a pending hardware serial check on the single route fails the page") {
    sign { path, _ ->
      if (path == batchPath) HttpStatusCode.NotFound to "" else HttpStatusCode.OK to pending
    }.getError().shouldBeInstanceOf<HardwareVerificationRequiredError>()
  }

  test("a forbidden single route fails the page") {
    sign { _, _ -> HttpStatusCode.Forbidden to "{}" }
      .getError().shouldBeInstanceOf<HttpError.ClientError>()
      .response.status shouldBe HttpStatusCode.Forbidden
  }

  test("a page holds 1 to 50 PSBTs") {
    shouldThrow<IllegalArgumentException> { sign(page = emptyList()) { _, _ -> error("Not sent.") } }
    shouldThrow<IllegalArgumentException> {
      sign(page = List(51) { PsbtMock }) { _, _ -> error("Not sent.") }
    }
  }
})
