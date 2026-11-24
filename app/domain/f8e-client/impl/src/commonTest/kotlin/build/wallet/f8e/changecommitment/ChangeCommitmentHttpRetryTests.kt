package build.wallet.f8e.changecommitment

import bitkey.datadog.DatadogSpan
import bitkey.datadog.DatadogTracer
import bitkey.datadog.TracerHeaders
import build.wallet.account.AccountServiceFake
import build.wallet.account.analytics.AppInstallationDaoMock
import build.wallet.analytics.events.PlatformInfoProviderMock
import build.wallet.auth.AppAuthKeyMessageSignerMock
import build.wallet.auth.AuthTokensServiceFake
import build.wallet.auth.SignedAccessTokenCacheFake
import build.wallet.availability.NetworkReachabilityProviderMock
import build.wallet.bitkey.auth.AppGlobalAuthPublicKeyMock
import build.wallet.bitkey.f8e.FullAccountIdMock
import build.wallet.bitkey.keybox.KeyboxMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.auth.HwFactorProofOfPossession
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.f8e.client.AuthenticatedF8eHttpClientFactory
import build.wallet.f8e.client.plugins.withEnvironment
import build.wallet.f8e.debug.NetworkingDebugServiceFake
import build.wallet.firmware.FirmwareDeviceInfoDaoMock
import build.wallet.firmware.FirmwareDeviceInfoMock
import build.wallet.keybox.KeyboxDaoMock
import build.wallet.ktor.result.EmptyResponseBody
import build.wallet.ktor.result.bodyResult
import build.wallet.platform.config.AppVariant
import build.wallet.platform.connectivity.InternetConnectionCheckerFake
import build.wallet.platform.device.DeviceInfoProviderMock
import build.wallet.platform.settings.CountryCodeGuesserMock
import build.wallet.time.ClockFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.plugins.SocketTimeoutException
import io.ktor.client.request.get

class ChangeCommitmentHttpRetryTests : FunSpec({
  val reachability = NetworkReachabilityProviderMock("commitment", turbines::create)
  val firmwareInfo = FirmwareDeviceInfoDaoMock(turbines::create)
  val keybox = KeyboxDaoMock(turbines::create, KeyboxMock)
  val tracer = object : DatadogTracer {
    override fun buildSpan(spanName: String): DatadogSpan = object : DatadogSpan {
      override var resourceName: String? = null
      override fun setTag(key: String, value: String) = Unit
      override fun finish() = Unit
      override fun finish(cause: Throwable) = Unit
    }
    override fun buildSpan(spanName: String, parentSpan: DatadogSpan) = buildSpan(spanName)
    override fun inject(span: DatadogSpan) = TracerHeaders(emptyMap())
  }
  beforeTest { firmwareInfo.setDeviceInfo(FirmwareDeviceInfoMock) }
  afterTest {
    reachability.updateNetworkReachabilityForConnectionCalls.expectMostRecentItem()
  }

  listOf(false, true).forEach { register ->
    test(if (register) "commitment replacement timeout sends only one POST" else "ordinary request retains factory socket timeout retries") {
      var requestCount = 0
      val http = AuthenticatedF8eHttpClientFactory(
        appVariant = AppVariant.Development,
        platformInfoProvider = PlatformInfoProviderMock(),
        authTokensService = AuthTokensServiceFake(),
        accountService = AccountServiceFake(),
        datadogTracer = tracer,
        deviceInfoProvider = DeviceInfoProviderMock(),
        keyboxDao = keybox,
        appAuthKeyMessageSigner = AppAuthKeyMessageSignerMock(),
        signedAccessTokenCache = SignedAccessTokenCacheFake(),
        appInstallationDao = AppInstallationDaoMock(),
        firmwareDeviceInfoDao = firmwareInfo,
        countryCodeGuesser = CountryCodeGuesserMock(),
        networkReachabilityProvider = reachability,
        internetConnectionChecker = InternetConnectionCheckerFake(),
        networkingDebugService = NetworkingDebugServiceFake(),
        engine = MockEngine { requestCount += 1; throw SocketTimeoutException(it) },
        clock = ClockFake()
      ).createClient()
      try {
        if (register) {
          RegisterChangeCommitmentF8eClientImpl(ContractF8eClient(http)).register(
            f8eEnvironment = F8eEnvironment.Development,
            fullAccountId = FullAccountIdMock,
            keysetId = "keyset",
            appAuthKey = AppGlobalAuthPublicKeyMock,
            proof = PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession("hardware-signature", "captured-token")),
            commitment = RegisterChangeCommitmentRequest("11".repeat(32), 7, 12, 1)
          ).isErr.shouldBeTrue()
          requestCount shouldBe 1
        } else {
          http.bodyResult<EmptyResponseBody> {
            get("/control") { withEnvironment(F8eEnvironment.Development) }
          }.isErr.shouldBeTrue()
          requestCount shouldBe 3
        }
      } finally {
        http.close()
      }
    }
  }
})
