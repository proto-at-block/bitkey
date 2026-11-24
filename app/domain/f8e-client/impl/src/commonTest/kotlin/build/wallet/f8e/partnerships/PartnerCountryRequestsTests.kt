package build.wallet.f8e.partnerships

import bitkey.f8e.partnerships.TransferLinkF8eClientImpl
import build.wallet.account.analytics.AppInstallationDaoMock
import build.wallet.analytics.events.PlatformInfoProviderMock
import build.wallet.f8e.client.plugins.PlatformInfoAttribute
import build.wallet.f8e.client.plugins.TargetingHeadersPlugin
import build.wallet.platform.settings.CountryCodeGuesserMock
import io.ktor.client.request.get
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.encrypt.WsmVerifierMock
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.client.F8eHttpClient
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.money.currency.USD
import build.wallet.partnerships.PartnerCountryPreference
import build.wallet.partnerships.PartnerCountryPreferenceRepositoryFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.content.OutgoingContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PartnerCountryRequestsTests : FunSpec({
  val preference = PartnerCountryPreferenceRepositoryFake()
  val requests = mutableListOf<Triple<String, String?, String?>>()
  val engine = MockEngine { request ->
    val country = request.url.parameters["country"] ?: run {
      val content = request.body as? OutgoingContent.ByteArrayContent
      content?.bytes()?.takeIf { it.isNotEmpty() }?.let { bytes ->
        Json.parseToJsonElement(bytes.decodeToString()).jsonObject["country"]?.jsonPrimitive?.content
      }
    }
    requests += Triple(request.url.encodedPath, country, request.headers["Bitkey-Device-Region"])
    // Country routing must be correct even when the partner API itself is unavailable.
    respondError(HttpStatusCode.ServiceUnavailable)
  }
  val httpClient = HttpClient(engine) {
    defaultRequest {
      url("https://example.com")
      contentType(ContentType.Application.Json)
      attributes.put(PlatformInfoAttribute, PlatformInfoProviderMock().getPlatformInfo())
    }
    install(ContentNegotiation) { json() }
    install(TargetingHeadersPlugin) {
      appInstallationDao = AppInstallationDaoMock()
      countryCodeGuesser = CountryCodeGuesserMock()
    }
  }
  val f8e = object : F8eHttpClient {
    override val wsmVerifier = WsmVerifierMock()
    override suspend fun authenticated() = httpClient
    override suspend fun unauthenticated() = httpClient
  }
  val accountId = FullAccountId("test-account")
  val environment = F8eEnvironment.Development
  val purchaseOptions = GetPurchaseOptionsF8eClientImpl(preference, f8e)
  val purchaseQuotes = GetPurchaseQuoteListF8eClientImpl(preference, f8e)
  val saleOptions = GetSaleOptionsF8eClientImpl(preference, f8e)
  val saleQuotes = GetSaleQuoteListF8eClientImpl(preference, f8e)
  val transfers = GetTransferPartnerListF8eClientImpl(preference, f8e)
  val transferLinks = TransferLinkF8eClientImpl(f8e, preference)
  val calls: List<Pair<String, suspend () -> Unit>> = listOf(
    "/api/partnerships/purchases/options" to { purchaseOptions.purchaseOptions(accountId, environment, USD); Unit },
    "/api/partnerships/purchases/quotes" to {
      purchaseQuotes.purchaseQuotes(accountId, environment, FiatMoney.usd(100.0), "CARD"); Unit
    },
    "/api/partnerships/sales/options" to { saleOptions.saleOptions(accountId, environment, USD); Unit },
    "/api/partnerships/sales/quotes" to {
      saleQuotes.getSaleQuotes(accountId, environment, BitcoinMoney.zero(), USD); Unit
    },
    "/api/partnerships/transfers" to { transfers.getTransferPartners(accountId, environment); Unit },
    "/api/partnerships/transfer-links" to { transferLinks.getTransferPartners(accountId, environment); Unit }
  )

  beforeTest {
    requests.clear()
    preference.reset()
  }
  afterSpec { httpClient.close() }

  test("partner country targeting does not leak into other requests") {
    preference.preference = PartnerCountryPreference.Selected("SG")
    purchaseOptions.purchaseOptions(accountId, environment, USD)
    httpClient.get("/api/accounts/test-account/config")
    requests.shouldBe(
      listOf(
        Triple("/api/partnerships/purchases/options", "SG", "SG"),
        Triple("/api/accounts/test-account/config", null, "US")
      )
    )
  }

  calls.forEach { (path, call) ->
    test("$path uses the saved country for both partner filtering and targeting headers") {
      preference.preference = PartnerCountryPreference.Selected("SG")
      call()
      preference.preference = PartnerCountryPreference.Selected("GB")
      call()
      requests.shouldBe(listOf(Triple(path, "SG", "SG"), Triple(path, "GB", "GB")))
    }

    test("$path uses the device country in System mode") {
      preference.systemCountry = "PL"
      call()
      requests.shouldBe(listOf(Triple(path, "PL", "PL")))
    }

    test("$path uppercases the automatic country for both filtering and targeting") {
      preference.systemCountry = "gb"
      call()
      requests.shouldBe(listOf(Triple(path, "GB", "GB")))
    }

    test("$path suspends and restores the saved country for both filtering and targeting") {
      preference.preference = PartnerCountryPreference.Selected("SG")
      call()
      preference.isEnabled = false
      call()
      preference.isEnabled = true
      call()
      requests.shouldBe(
        listOf(Triple(path, "SG", "SG"), Triple(path, "US", "US"), Triple(path, "SG", "SG"))
      )
      preference.preference.shouldBe(PartnerCountryPreference.Selected("SG"))
    }

    test("$path preserves automatic country codes outside the manual picker") {
      preference.systemCountry = "XK"
      call()
      requests.shouldBe(listOf(Triple(path, "XK", "XK")))
    }

    test("$path preserves the existing request when the device guess is empty") {
      preference.systemCountry = null
      call()
      requests.shouldBe(listOf(Triple(path, "", "")))
    }
  }
})
