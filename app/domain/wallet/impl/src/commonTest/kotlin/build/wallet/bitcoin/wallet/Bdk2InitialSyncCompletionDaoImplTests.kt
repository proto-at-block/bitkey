package build.wallet.bitcoin.wallet

import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.testing.shouldBeOk
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class Bdk2InitialSyncCompletionDaoImplTests : FunSpec({
  val keyValueStoreFactory = KeyValueStoreFactoryFake()
  val dao = Bdk2InitialSyncCompletionDaoImpl(keyValueStoreFactory)

  beforeTest {
    keyValueStoreFactory.clear()
  }

  test("wallet is incomplete until marked complete") {
    dao.isComplete("wallet-a").shouldBeOk(false)

    dao.markComplete("wallet-a").shouldBeOk()

    dao.isComplete("wallet-a").shouldBeOk(true)
    dao.isComplete("wallet-b").shouldBeOk(false)
  }

  test("unversioned completion markers are not honored") {
    keyValueStoreFactory.getOrCreate("Bdk2InitialSyncCompletion")
      .putBoolean("completed-wallet-a", true)

    dao.isComplete("wallet-a").shouldBeOk(false)
  }

  test("invalidateAll clears every wallet's marker") {
    dao.markComplete("wallet-a").shouldBeOk()
    dao.markComplete("wallet-b").shouldBeOk()

    dao.invalidateAll().shouldBeOk()

    dao.isComplete("wallet-a").shouldBeOk(false)
    dao.isComplete("wallet-b").shouldBeOk(false)
  }

  test("invalidateAll keeps keys it doesn't own") {
    // Like iOS, the fake backs every store with the same settings.
    val otherStore = keyValueStoreFactory.getOrCreate("SomeOtherStore")
    otherStore.putBoolean("theme-preference", true)
    dao.markComplete("wallet-a").shouldBeOk()

    dao.invalidateAll().shouldBeOk()

    dao.isComplete("wallet-a").shouldBeOk(false)
    otherStore.getBoolean("theme-preference", defaultValue = false).shouldBe(true)
  }
})
