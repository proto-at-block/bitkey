package build.wallet.bitcoin.metadata

import app.cash.turbine.test
import build.wallet.store.KeyValueStoreFactoryFake
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first

class CoinControlPreferenceImplTests : FunSpec({
  val keyValueStoreFactory = KeyValueStoreFactoryFake()

  beforeTest {
    keyValueStoreFactory.clear()
  }

  test("coin control is off until it's turned on") {
    CoinControlPreferenceImpl(keyValueStoreFactory).isEnabled().first().shouldBe(false)
  }

  test("turning coin control on and off emits each change") {
    val preference = CoinControlPreferenceImpl(keyValueStoreFactory)

    preference.isEnabled().test {
      awaitItem().shouldBe(false)

      preference.set(true).shouldBe(Ok(Unit))
      awaitItem().shouldBe(true)

      preference.set(false).shouldBe(Ok(Unit))
      awaitItem().shouldBe(false)
    }
  }

  test("the choice is read back from the store") {
    CoinControlPreferenceImpl(keyValueStoreFactory).set(true)

    CoinControlPreferenceImpl(keyValueStoreFactory).isEnabled().first().shouldBe(true)
  }

  test("clearing turns coin control off") {
    val preference = CoinControlPreferenceImpl(keyValueStoreFactory)
    preference.set(true)

    preference.clear().shouldBe(Ok(Unit))

    preference.isEnabled().first().shouldBe(false)
    CoinControlPreferenceImpl(keyValueStoreFactory).isEnabled().first().shouldBe(false)
  }
})
