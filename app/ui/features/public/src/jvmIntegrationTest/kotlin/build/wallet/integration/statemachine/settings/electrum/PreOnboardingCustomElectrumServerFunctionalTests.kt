package build.wallet.integration.statemachine.settings.electrum

import build.wallet.bitcoin.sync.ElectrumServer.Custom
import build.wallet.bitcoin.sync.ElectrumServer.F8eDefined
import build.wallet.bitcoin.sync.ElectrumServerDetails
import build.wallet.bitcoin.sync.ElectrumServerSetting
import build.wallet.testing.AppTester.Companion.launchNewApp
import build.wallet.testing.ext.getActiveWallet
import build.wallet.testing.ext.onboardFullAccountWithFakeHardware
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import build.wallet.withRealTimeout
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.seconds

/**
 * Covers a custom Electrum server set before onboarding, as the logged-out entry point does.
 *
 * These tests check that the setting survives onboarding and that wallet syncs after onboarding
 * use it without falling back to a default server. They don't observe every Electrum connection
 * made during onboarding, so they don't prove the default server is never contacted.
 */
class PreOnboardingCustomElectrumServerFunctionalTests : FunSpec({

  test("custom Electrum server set before onboarding is still used after onboarding") {
    val app = launchNewApp()

    // Deliberately unreachable: if the sync succeeds, it must have gone to some other (default)
    // Electrum server instead of the one the customer chose.
    val customServer = Custom(
      ElectrumServerDetails(protocol = "tcp", host = "127.0.0.1", port = "1")
    )
    app.electrumServerSettingProvider.setUserDefinedServer(customServer)

    app.onboardFullAccountWithFakeHardware()

    // The pre-onboarding preference survives onboarding untouched.
    app.electrumServerSettingProvider.get().first()
      .shouldBe(ElectrumServerSetting.UserDefined(customServer))

    // A sync after onboarding uses it, without falling back to a default server.
    app.getActiveWallet().sync().shouldBeErrOfType<Error>()
  }

  test("reachable custom Electrum server set before onboarding syncs successfully") {
    // Control for the test above: same flow, but the custom server points at the test
    // environment's real Electrum backend, so the failure above can only come from the server
    // choice. Use the backend-provided endpoint rather than a hard-coded host, since it differs
    // between local runs (localhost) and the containerized runner (toxiproxy).
    val app = launchNewApp()
    val backendServer = withRealTimeout(30.seconds) {
      app.electrumServerSettingProvider.get()
        .first { it.server is F8eDefined }
        .server
    }
    val customServer = Custom(backendServer.electrumServerDetails)
    app.electrumServerSettingProvider.setUserDefinedServer(customServer)

    app.onboardFullAccountWithFakeHardware()

    app.getActiveWallet().sync().shouldBeOk()
  }
})
