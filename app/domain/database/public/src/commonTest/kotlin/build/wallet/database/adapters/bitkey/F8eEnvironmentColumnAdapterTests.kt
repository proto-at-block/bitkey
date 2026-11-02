package build.wallet.database.adapters.bitkey

import build.wallet.f8e.F8eEnvironment.*
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class F8eEnvironmentColumnAdapterTests : FunSpec({
  test("environments survive a database column round trip") {
    listOf(Production, Staging, Development, Local, ForceOffline, Custom("https://example.com"))
      .forEach { environment ->
        F8eEnvironmentColumnAdapter
          .decode(F8eEnvironmentColumnAdapter.encode(environment))
          .shouldBe(environment)
      }
  }

  test("read existing ForceOffline values without a database migration") {
    F8eEnvironmentColumnAdapter.decode("ForceOffline").shouldBe(ForceOffline)
    F8eEnvironmentColumnAdapter.decode("force_offline").shouldBe(ForceOffline)
  }
})
