package build.wallet.bitcoin.bdk

import bitkey.datadog.DatadogRumMonitorFake
import build.wallet.availability.NetworkConnection
import build.wallet.availability.NetworkReachability
import build.wallet.availability.NetworkReachabilityProviderMock
import build.wallet.bdk.bindings.BdkError
import build.wallet.bitcoin.BitcoinNetworkType.BITCOIN
import build.wallet.bitcoin.sync.ElectrumReachability.ElectrumReachabilityError
import build.wallet.bitcoin.sync.ElectrumReachabilityMock
import build.wallet.bitcoin.sync.ElectrumServer.Blockstream
import build.wallet.bitcoin.sync.ElectrumServerSetting.Default
import build.wallet.bitcoin.sync.ElectrumServerSettingProviderMock
import build.wallet.bitcoin.sync.F8eDefinedElectrumServerMock
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.turbines
import build.wallet.platform.device.DeviceInfoProviderMock
import build.wallet.testing.shouldBeErrOfType
import build.wallet.time.ClockFake
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import uniffi.bdk.NoPointer
import uniffi.bdk.Persister

class BdkWalletSyncerV2ImplTests : FunSpec({
  val reachabilityMock = ElectrumReachabilityMock(reachableResult = Ok(Unit))
  val datadogRumMonitor = DatadogRumMonitorFake(turbines::create)
  val deviceInfoProvider = DeviceInfoProviderMock()
  val electrumServerSettingProvider =
    ElectrumServerSettingProviderMock(
      turbines::create,
      initialSetting = Default(F8eDefinedElectrumServerMock)
    )
  val networkReachabilityProvider = NetworkReachabilityProviderMock("", turbines::create)
  val persister = Persister(NoPointer)

  lateinit var electrumClient: ElectrumClientFake
  lateinit var electrumClientFactory: ElectrumClientFactoryFake
  lateinit var walletSyncer: BdkWalletSyncerV2Impl

  beforeEach {
    reachabilityMock.reachableResult = Ok(Unit)
    electrumClient = ElectrumClientFake()
    electrumClientFactory = ElectrumClientFactoryFake(electrumClient)
    walletSyncer =
      BdkWalletSyncerV2Impl(
        clock = ClockFake(),
        datadogRumMonitor = datadogRumMonitor,
        deviceInfoProvider = deviceInfoProvider,
        electrumServerSettingProvider = electrumServerSettingProvider,
        electrumReachability = reachabilityMock,
        networkReachabilityProvider = networkReachabilityProvider,
        electrumClientProvider = ElectrumClientProviderFake(electrumClientFactory)
      )
  }

  test("uses full scan when wallet has no checkpoint") {
    val wallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 0u)

    walletSyncer.sync(wallet, persister, BITCOIN)

    electrumClient.fullScanCalls.size.shouldBe(1)
    // Nothing unconfirmed to evict, so no follow-up sync.
    electrumClient.syncCalls.shouldBeEmpty()
    wallet.appliedUpdate.shouldBe(electrumClient.update)
    wallet.persistCalls.shouldBe(1)

    datadogRumMonitor.startResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")

    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
      .shouldBeTypeOf<NetworkReachabilityProviderMock.UpdateNetworkReachabilityForConnectionParams>()
      .apply {
        connection.shouldBeTypeOf<NetworkConnection.ElectrumSyncerNetworkConnection>()
        reachability.shouldBe(NetworkReachability.REACHABLE)
      }
  }

  test("force full scan uses a full scan when wallet has a checkpoint") {
    val wallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 100u)

    walletSyncer.sync(wallet, persister, BITCOIN, forceFullScan = true)

    electrumClient.fullScanCalls.size.shouldBe(1)
    electrumClient.syncCalls.shouldBeEmpty()
    wallet.appliedUpdate.shouldBe(electrumClient.update)
    datadogRumMonitor.startResourceLoadingCalls.awaitItem()
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem()
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
  }

  test("full scan syncs revealed scripts to evict dropped unconfirmed transactions") {
    val wallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 100u, hasUnconfirmedTransaction = true)

    walletSyncer.sync(wallet, persister, BITCOIN, forceFullScan = true)

    electrumClient.fullScanCalls.size.shouldBe(1)
    electrumClient.syncCalls.size.shouldBe(1)
    wallet.revealedSpksSyncCalls.shouldBe(1)
    wallet.syncLookahead.shouldBe(null)
    wallet.applyUpdateCalls.shouldBe(2)
    wallet.persistCalls.shouldBe(2)
    datadogRumMonitor.startResourceLoadingCalls.awaitItem()
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem()
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
  }

  test("full scan still succeeds when the eviction sync fails") {
    val wallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 100u, hasUnconfirmedTransaction = true)
    electrumClient.syncError = IllegalStateException("eviction sync failed")

    walletSyncer.sync(wallet, persister, BITCOIN, forceFullScan = true).shouldBe(Ok(Unit))

    electrumClient.syncCalls.size.shouldBe(1)
    wallet.applyUpdateCalls.shouldBe(1)
    wallet.persistCalls.shouldBe(1)
    datadogRumMonitor.startResourceLoadingCalls.awaitItem()
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem()
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
      .shouldBeTypeOf<NetworkReachabilityProviderMock.UpdateNetworkReachabilityForConnectionParams>()
      .reachability.shouldBe(NetworkReachability.REACHABLE)
  }

  test("incremental sync does not add a revealed scripts sync") {
    val wallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 100u, hasUnconfirmedTransaction = true)

    walletSyncer.sync(wallet, persister, BITCOIN)

    electrumClient.syncCalls.size.shouldBe(1)
    wallet.revealedSpksSyncCalls.shouldBe(0)
    wallet.applyUpdateCalls.shouldBe(1)
    datadogRumMonitor.startResourceLoadingCalls.awaitItem()
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem()
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
  }

  test("uses sync with revealed spks and a lookahead when wallet has checkpoint") {
    val wallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 100u)

    walletSyncer.sync(wallet, persister, BITCOIN)

    electrumClient.syncCalls.size.shouldBe(1)
    electrumClient.fullScanCalls.shouldBeEmpty()
    wallet.syncLookahead.shouldBe(BdkWalletSyncerV2.PERIODIC_SYNC_LOOKAHEAD)
    wallet.appliedUpdate.shouldBe(electrumClient.update)
    wallet.persistCalls.shouldBe(1)

    datadogRumMonitor.startResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
  }

  test("passes the requested lookahead to the incremental sync") {
    val wallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 100u)

    walletSyncer.sync(
      wallet,
      persister,
      BITCOIN,
      lookahead = BdkWalletSyncerV2.WIDE_SYNC_LOOKAHEAD
    )

    wallet.syncLookahead.shouldBe(BdkWalletSyncerV2.WIDE_SYNC_LOOKAHEAD)
    electrumClient.syncCalls.size.shouldBe(1)
    datadogRumMonitor.startResourceLoadingCalls.awaitItem()
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem()
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
  }

  test("concurrent syncs wait instead of returning without scanning") {
    val firstScanStarted = CompletableDeferred<Unit>()
    val releaseFirstScan = CompletableDeferred<Unit>()
    electrumClient.onFullScan = {
      if (electrumClient.fullScanCalls.size == 1) {
        firstScanStarted.complete(Unit)
        runBlocking { releaseFirstScan.await() }
      }
    }

    val firstWallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 0u)
    val secondWallet = BdkWalletSyncerV2WalletFake(checkpointHeight = 0u)
    val backgroundScope = createBackgroundScope()

    val firstSync = backgroundScope.launch(Dispatchers.Default) {
      walletSyncer.sync(firstWallet, persister, BITCOIN)
    }
    firstScanStarted.await()

    val secondSync = backgroundScope.launch(Dispatchers.Default) {
      walletSyncer.sync(secondWallet, persister, BITCOIN)
    }

    releaseFirstScan.complete(Unit)
    firstSync.join()
    secondSync.join()

    electrumClient.fullScanCalls.size.shouldBe(2)
    firstWallet.persistCalls.shouldBe(1)
    secondWallet.persistCalls.shouldBe(1)

    datadogRumMonitor.startResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    datadogRumMonitor.startResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
  }

  test("uses backup server when primary is unreachable") {
    reachabilityMock.reachableResult =
      Err(
        ElectrumReachabilityError.Unreachable(BdkError.Generic(null, null))
      )

    walletSyncer.sync(BdkWalletSyncerV2WalletFake(0u), persister, BITCOIN)

    datadogRumMonitor.addErrorCalls.awaitItem()
      .shouldBe("Error Connecting To Primary Electrum Server")
    datadogRumMonitor.startResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    datadogRumMonitor.stopResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()

    electrumClientFactory.requestedUrls.last().shouldBe(
      Blockstream(BITCOIN, isAndroidEmulator = false).electrumServerDetails.url()
    )
  }

  test("reports the Bitcoin network as unreachable when Electrum fails") {
    electrumClient.onFullScan = { throw ElectrumConnectionsDisabledException() }

    walletSyncer.sync(BdkWalletSyncerV2WalletFake(0u), persister, BITCOIN)

    datadogRumMonitor.startResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    datadogRumMonitor.addErrorCalls.awaitItem().shouldBe("Error connecting to Electrum")
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
      .shouldBeTypeOf<NetworkReachabilityProviderMock.UpdateNetworkReachabilityForConnectionParams>()
      .apply {
        connection.shouldBeTypeOf<NetworkConnection.ElectrumSyncerNetworkConnection>()
        reachability.shouldBe(NetworkReachability.UNREACHABLE)
      }
  }

  test("a local sync failure after a successful scan reports the Bitcoin network as reachable") {
    val wallet = BdkWalletSyncerV2WalletFake(0u).apply {
      persistError = IllegalStateException("simulated persist failure")
    }

    walletSyncer.sync(wallet, persister, BITCOIN).shouldBeErrOfType<BdkError>()

    datadogRumMonitor.startResourceLoadingCalls.awaitItem().shouldBe("BDK Wallet Sync")
    networkReachabilityProvider.updateNetworkReachabilityForConnectionCalls.awaitItem()
      .shouldBeTypeOf<NetworkReachabilityProviderMock.UpdateNetworkReachabilityForConnectionParams>()
      .reachability.shouldBe(NetworkReachability.REACHABLE)
  }
})
