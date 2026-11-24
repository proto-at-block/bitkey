package build.wallet.nfc.interceptors

import bitkey.account.HardwareType
import bitkey.auth.AccessToken
import bitkey.datadog.DatadogRumMonitorFake
import bitkey.datadog.DatadogSpan
import bitkey.datadog.DatadogTracer
import bitkey.datadog.TracerHeaders
import build.wallet.analytics.events.EventTrackerMock
import build.wallet.bitkey.auth.AppGlobalAuthPublicKeyMock
import build.wallet.bitkey.auth.HwAuthPublicKeyMock
import build.wallet.bitkey.f8e.FullAccountIdMock
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.changecommitment.ChangeCommitmentAuthorization
import build.wallet.changecommitment.ChangeCommitmentAuthorizationRequest
import build.wallet.changecommitment.ChangeCommitmentAuthorizationTransactionProviderImpl
import build.wallet.changecommitment.ChangeCommitmentRegistrationRequest
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.F8eEnvironment
import build.wallet.firmware.FirmwareDeviceInfoMock
import build.wallet.nfc.NfcException
import build.wallet.nfc.NfcSession
import build.wallet.nfc.NfcSessionFake
import build.wallet.nfc.W3NfcCommandsMock
import build.wallet.nfc.platform.ConfirmationHandles
import build.wallet.nfc.platform.ConfirmationResult
import build.wallet.nfc.platform.HardwareInteraction
import build.wallet.nfc.platform.W3NfcCommands
import build.wallet.nfc.platform.confirmationResultMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class ChangeCommitmentInterceptorTests : FunSpec({
  val base = W3NfcCommandsMock(turbines::create)
  val rum = DatadogRumMonitorFake(turbines::create)
  val events = EventTrackerMock(turbines::create)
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
  val session = NfcSessionFake()
  val request = ChangeCommitmentAuthorizationRequest(
    ChangeCommitmentRegistrationRequest(
      FullAccountIdMock, F8eEnvironment.Development, AppGlobalAuthPublicKeyMock, HardwareType.W3,
      PrivateSpendingKeysetMock, ChangeCommitmentWindow(7, 12, 1), HwAuthPublicKeyMock
    ), AccessToken("token"), "nonce", "binding"
  )
  val provider = ChangeCommitmentAuthorizationTransactionProviderImpl()
  val handles = ConfirmationHandles(listOf(1u), listOf(2u))
  val commitment = ConfirmationResult.DeriveChangeCommitment(List(32) { 3u }, 7u, 12u, List(64) { 4u })
  var calls = 0
  var fail = false
  val device = object : W3NfcCommands by base {
    override suspend fun getDeviceInfo(session: NfcSession) = FirmwareDeviceInfoMock.copy(hwRevision = "w3a-core-evt")
    override suspend fun deriveChangeCommitment(
      session: NfcSession, version: UInt, rangeStart: UInt, rangeCount: UInt,
      leafVersion: UInt, entityId: String, nonce: String, tokenBinding: String,
    ): HardwareInteraction<ConfirmationResult.DeriveChangeCommitment> {
      calls += 1
      listOf(version, rangeStart, rangeCount, leafVersion) shouldBe listOf(1u, 7u, 5u, 1u)
      if (fail) throw NfcException.CanBeRetried.TransceiveFailure("lost initiation response", null)
      return HardwareInteraction.RequiresConfirmation(
        handles, confirmationResultMapper<ConfirmationResult.DeriveChangeCommitment> {
          HardwareInteraction.Completed(it.shouldBeInstanceOf<ConfirmationResult.DeriveChangeCommitment>())
        }
      )
    }
  }
  beforeTest { calls = 0; fail = false }
  afterTest {
    rum.startResourceLoadingCalls.expectMostRecentItem()
    rum.stopResourceLoadingCalls.expectMostRecentItem()
    if (fail) rum.stopResourceLoadingErrorCalls.expectMostRecentItem() else rum.stopResourceLoadingErrorCalls.expectNoEvents()
  }

  test("production retry and metrics wrappers deliver the dedicated operation and completion") {
    var interaction: HardwareInteraction<ChangeCommitmentAuthorization>? = null
    val effect: NfcEffect = { s, commands -> interaction = provider(request)(s, commands) }
    retryCommands()(collectMetrics(rum, tracer, events)(effect))(session, device)
    calls shouldBe 1
    val pending = interaction.shouldBeInstanceOf<HardwareInteraction.RequiresConfirmation<*>>()
    pending.handles shouldBe handles
    val result = pending.mapResult.mapResult(commitment).shouldBeInstanceOf<HardwareInteraction.Completed<ChangeCommitmentAuthorization>>()
    result.result.request shouldBe request
    result.result.deviceCommitment!!.root shouldBe commitment.root
  }

  test("lost initiation response passes through both wrappers without starting a second device approval") {
    fail = true
    val effect: NfcEffect = { s, commands -> provider(request)(s, commands); Unit }
    shouldThrow<NfcException.CanBeRetried.TransceiveFailure> {
      retryCommands()(collectMetrics(rum, tracer, events)(effect))(session, device)
    }
    calls shouldBe 1
  }
})
