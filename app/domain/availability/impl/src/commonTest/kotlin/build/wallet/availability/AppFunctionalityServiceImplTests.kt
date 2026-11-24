@file:OptIn(ExperimentalCoroutinesApi::class)

package build.wallet.availability

import app.cash.turbine.test
import bitkey.account.AccountConfigServiceFake
import build.wallet.availability.AppFunctionalityStatus.FullFunctionality
import build.wallet.availability.AppFunctionalityStatus.LimitedFunctionality
import build.wallet.availability.AuthSignatureStatus.Unauthenticated
import build.wallet.availability.NetworkConnection.HttpClientNetworkConnection.F8e
import build.wallet.availability.NetworkReachability.REACHABLE
import build.wallet.availability.NetworkReachability.UNREACHABLE
import build.wallet.bitcoin.sync.ElectrumServer
import build.wallet.bitcoin.sync.ElectrumServerDetails
import build.wallet.bitcoin.sync.ElectrumServerSetting
import build.wallet.bitcoin.sync.ElectrumServerSettingProvider
import build.wallet.bitcoin.sync.ElectrumServerSettingProviderMock
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.turbines
import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.F8eEnvironment.Development
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.PlaintextElectrumServerFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.platform.config.AppVariant.Customer
import build.wallet.platform.config.AppVariant.Emergency
import build.wallet.sqldelight.inMemorySqlDriver
import build.wallet.time.ClockFake
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

class AppFunctionalityServiceImplTests : FunSpec({

  val accountConfigService = AccountConfigServiceFake()
  val clock = ClockFake()
  val networkReachabilityProvider = NetworkReachabilityProviderFake()
  val f8eAuthSignatureStatusProvider = F8eAuthSignatureStatusProviderImpl()
  val electrumServerSettingProvider = ElectrumServerSettingProviderMock(turbines::create)
  val featureFlagDao = FeatureFlagDaoFake()
  val bitcoinNetworkFlag = PlaintextElectrumServerFeatureFlag(featureFlagDao)
  val customServerSetting = ElectrumServerSetting.UserDefined(
    ElectrumServer.Custom(ElectrumServerDetails(host = "umbrel.local", port = "50002"))
  )
  lateinit var networkReachabilityEventDao: NetworkReachabilityEventDao
  lateinit var service: AppFunctionalityServiceImpl

  beforeTest {
    accountConfigService.reset()
    clock.reset()
    networkReachabilityProvider.reset()
    f8eAuthSignatureStatusProvider.clear()
    electrumServerSettingProvider.reset()
    featureFlagDao.reset()
    bitcoinNetworkFlag.reset()

    networkReachabilityEventDao = NetworkReachabilityEventDaoImpl(
      clock = clock,
      databaseProvider = BitkeyDatabaseProviderImpl(inMemorySqlDriver().factory)
    )

    service = AppFunctionalityServiceImpl(
      accountConfigService = accountConfigService,
      networkReachabilityEventDao = networkReachabilityEventDao,
      networkReachabilityProvider = networkReachabilityProvider,
      f8eAuthSignatureStatusProvider = f8eAuthSignatureStatusProvider,
      appVariant = Customer,
      electrumServerSettingProvider = electrumServerSettingProvider,
      plaintextElectrumServerFeatureFlag = bitcoinNetworkFlag
    )
  }

  test("assume full functionality by default before syncing") {
    service.status.test {
      awaitItem().shouldBe(FullFunctionality)
    }
  }

  test("limited functionality on start when internet becomes unreachable") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.status.test {
      awaitItem().shouldBe(FullFunctionality) // default value

      networkReachabilityProvider.internetReachabilityFlow.value = UNREACHABLE

      awaitItem().shouldBe(
        LimitedFunctionality(
          cause = InternetUnreachable(
            lastReachableTime = null,
            lastElectrumSyncReachableTime = null
          )
        )
      )
    }
  }

  test("eventual limited functionality when internet becomes unreachable") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.status.test {
      awaitItem().shouldBe(FullFunctionality) // default value

      networkReachabilityEventDao.insertReachabilityEvent(
        connection = NetworkConnection.ElectrumSyncerNetworkConnection,
        reachability = REACHABLE
      )
      networkReachabilityProvider.internetReachabilityFlow.value = UNREACHABLE

      awaitItem().shouldBe(
        LimitedFunctionality(
          cause = InternetUnreachable(
            lastReachableTime = clock.now,
            lastElectrumSyncReachableTime = clock.now
          )
        )
      )
    }
  }

  test("inactive app status when unauthenticated") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.status.test {
      awaitItem().shouldBe(FullFunctionality) // default value

      f8eAuthSignatureStatusProvider.updateAuthSignatureStatus(Unauthenticated)

      awaitItem().shouldBe(
        LimitedFunctionality(
          cause = InactiveApp
        )
      )
    }
  }

  test("limited f8e functionality when f8e becomes unreachable") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.status.test {
      awaitItem().shouldBe(FullFunctionality) // default value

      networkReachabilityProvider.f8eEnvironmentReachabilityFlow.value = UNREACHABLE

      awaitItem().shouldBe(
        LimitedFunctionality(
          cause = F8eUnreachable(
            lastReachableTime = null
          )
        )
      )
    }
  }

  test("eventual limited f8e functionality when f8e becomes unreachable") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.status.test {
      awaitItem().shouldBe(FullFunctionality) // default value

      networkReachabilityEventDao.insertReachabilityEvent(
        connection = F8e(Development),
        reachability = REACHABLE
      )
      networkReachabilityProvider.f8eEnvironmentReachabilityFlow.value = UNREACHABLE

      awaitItem().shouldBe(
        LimitedFunctionality(
          cause = F8eUnreachable(
            lastReachableTime = clock.now
          )
        )
      )
    }
  }

  test("Emergency Exit Kit variant has limited emergency access mode") {
    service = AppFunctionalityServiceImpl(
      accountConfigService = accountConfigService,
      networkReachabilityEventDao = networkReachabilityEventDao,
      networkReachabilityProvider = networkReachabilityProvider,
      f8eAuthSignatureStatusProvider = f8eAuthSignatureStatusProvider,
      appVariant = Emergency,
      electrumServerSettingProvider = electrumServerSettingProvider,
      plaintextElectrumServerFeatureFlag = bitcoinNetworkFlag
    )

    createBackgroundScope().launch {
      service.executeWork()
    }

    service.status.test {
      awaitItem().shouldBe(
        LimitedFunctionality(
          cause = EmergencyExitMode
        )
      )
    }
  }

  test("EEK recovery in normal app has limited emergency access mode") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.status.test {
      awaitItem().shouldBe(FullFunctionality) // default value

      accountConfigService.setF8eEnvironment(F8eEnvironment.ForceOffline)

      awaitItem().shouldBe(
        LimitedFunctionality(
          cause = EmergencyExitMode
        )
      )
    }
  }

  context("Bitcoin network unreachable") {
    val defaultServerCause = BitcoinNetworkUnreachable(usingCustomServer = false, lastSyncTime = null)

    beforeTest {
      bitcoinNetworkFlag.setFlagValue(true)
    }

    test("reports the Bitcoin network until it's reachable again, without disabling features") {
      createBackgroundScope().launch { service.executeWork() }

      service.status.test {
        awaitItem().shouldBe(FullFunctionality)

        networkReachabilityProvider.bitcoinNetworkReachabilityFlow.value = UNREACHABLE
        val status = awaitItem()
        status.shouldBe(LimitedFunctionality(cause = defaultServerCause))
        status.featureStates.shouldBe(FullFunctionality.featureStates)

        networkReachabilityProvider.bitcoinNetworkReachabilityFlow.value = REACHABLE
        awaitItem().shouldBe(FullFunctionality)
      }
    }

    test("reports a custom server") {
      electrumServerSettingProvider.electrumServerSetting.value = customServerSetting
      networkReachabilityProvider.bitcoinNetworkReachabilityFlow.value = UNREACHABLE
      createBackgroundScope().launch { service.executeWork() }

      service.status.test {
        awaitUntil(
          LimitedFunctionality(
            cause = BitcoinNetworkUnreachable(usingCustomServer = true, lastSyncTime = null)
          )
        )
      }
    }

    test("other causes take over") {
      networkReachabilityProvider.bitcoinNetworkReachabilityFlow.value = UNREACHABLE
      createBackgroundScope().launch { service.executeWork() }

      service.status.test {
        awaitUntil(LimitedFunctionality(cause = defaultServerCause))

        f8eAuthSignatureStatusProvider.updateAuthSignatureStatus(Unauthenticated)
        awaitItem().shouldBe(LimitedFunctionality(cause = InactiveApp))

        networkReachabilityProvider.internetReachabilityFlow.value = UNREACHABLE
        awaitItem().shouldBe(
          LimitedFunctionality(
            cause = InternetUnreachable(lastReachableTime = null, lastElectrumSyncReachableTime = null)
          )
        )
      }
    }

    test("Bitkey services being unreachable takes over") {
      networkReachabilityProvider.bitcoinNetworkReachabilityFlow.value = UNREACHABLE
      networkReachabilityProvider.f8eEnvironmentReachabilityFlow.value = UNREACHABLE
      createBackgroundScope().launch { service.executeWork() }

      service.status.test {
        val status = awaitUntil(
          LimitedFunctionality(
            cause = F8eUnreachable(lastReachableTime = null),
            additionalCauses = listOf(defaultServerCause)
          )
        )
        status.featureStates.shouldBe(F8eUnreachable(lastReachableTime = null).featureStates)
      }
    }

    test("other causes are still reported when the Electrum server setting never loads") {
      service = AppFunctionalityServiceImpl(
        accountConfigService = accountConfigService,
        networkReachabilityEventDao = networkReachabilityEventDao,
        networkReachabilityProvider = networkReachabilityProvider,
        f8eAuthSignatureStatusProvider = f8eAuthSignatureStatusProvider,
        appVariant = Customer,
        electrumServerSettingProvider = object : ElectrumServerSettingProvider {
          override fun get(): Flow<ElectrumServerSetting> = flow { awaitCancellation() }

          override suspend fun setUserDefinedServer(server: ElectrumServer): Result<Unit, Error> = Ok(Unit)
        },
        plaintextElectrumServerFeatureFlag = bitcoinNetworkFlag
      )
      createBackgroundScope().launch { service.executeWork() }

      service.status.test {
        awaitItem().shouldBe(FullFunctionality)

        f8eAuthSignatureStatusProvider.updateAuthSignatureStatus(Unauthenticated)
        awaitItem().shouldBe(LimitedFunctionality(cause = InactiveApp))
      }
    }

    test("no limited functionality while the flag is off") {
      bitcoinNetworkFlag.setFlagValue(false)
      createBackgroundScope().launch { service.executeWork() }

      service.status.test {
        awaitItem().shouldBe(FullFunctionality)

        networkReachabilityProvider.bitcoinNetworkReachabilityFlow.value = UNREACHABLE

        expectNoEvents()
      }
    }
  }
})
