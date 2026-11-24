package build.wallet.bitcoin.metadata

import app.cash.turbine.test
import build.wallet.account.AccountServiceFake
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.sqldelight.inMemorySqlDriver
import build.wallet.testing.shouldBeOk
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import kotlinx.datetime.Instant

class CoinControlGateImplTests : FunSpec({
  val sqlDriver = inMemorySqlDriver()
  val accountService = AccountServiceFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val coinControlFeatureFlag = CoinControlFeatureFlag(featureFlagDao)
  val coinControlPreference = CoinControlPreferenceFake()
  val account = WalletMetadataAccountId.fromAccountId(FullAccountMock.accountId)
  val outPoint = WalletUtxoOutPoint(BitcoinTransactionId("a".repeat(64)), 0u)

  lateinit var dao: WalletMetadataDao
  lateinit var gate: CoinControlGateImpl

  suspend fun setLocked(
    isFrozen: Boolean,
    atSeconds: Long,
  ) {
    dao.setUtxosFrozen(account, setOf(outPoint), isFrozen, now = Instant.fromEpochSeconds(atSeconds))
      .shouldBeOk()
  }

  beforeTest {
    accountService.reset()
    featureFlagDao.reset()
    coinControlPreference.reset()
    dao = WalletMetadataDaoImpl(BitkeyDatabaseProviderImpl(sqlDriver.factory))
    gate = CoinControlGateImpl(coinControlFeatureFlag, coinControlPreference, accountService, dao)
    accountService.setActiveAccount(FullAccountMock)
    coinControlFeatureFlag.setFlagValue(true)
  }

  test("with the flag on, coin control is off until the customer turns it on") {
    gate.isOnNow().shouldBeFalse()

    coinControlPreference.enabled.value = true

    gate.isOnNow().shouldBeTrue()
  }

  test("with the flag off, coin control is off even when the customer turned it on") {
    coinControlPreference.enabled.value = true
    setLocked(isFrozen = true, atSeconds = 1)
    coinControlFeatureFlag.setFlagValue(false)

    gate.isOnNow().shouldBeFalse()
  }

  test("a locked coin keeps coin control on while the preference is off") {
    // As after a restore, which brings back the locks but not this device's preference.
    setLocked(isFrozen = true, atSeconds = 1)

    gate.isOnNow().shouldBeTrue()
  }

  test("coin control turns off when the last lock is removed with the preference off") {
    setLocked(isFrozen = true, atSeconds = 1)

    gate.isOn().test {
      awaitItem().shouldBeTrue()
      setLocked(isFrozen = false, atSeconds = 2)
      awaitItem().shouldBeFalse()
    }
  }

  test("emits each change of the flag and the preference") {
    gate.isOn().test {
      awaitItem().shouldBeFalse()
      coinControlPreference.enabled.value = true
      awaitItem().shouldBeTrue()
      coinControlFeatureFlag.setFlagValue(false)
      awaitItem().shouldBeFalse()
      coinControlFeatureFlag.setFlagValue(true)
      awaitItem().shouldBeTrue()
    }
  }

  test("without an active account, only the preference counts") {
    accountService.reset()

    gate.isOnNow().shouldBeFalse()

    coinControlPreference.enabled.value = true

    gate.isOnNow().shouldBeTrue()
  }
})
