package build.wallet.recovery.sweep

import build.wallet.bdk.bindings.BdkError.Generic
import build.wallet.bdk.bindings.BdkError.InsufficientFunds
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScript
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.AppPrivateKeyDaoFake
import build.wallet.bitcoin.BitcoinNetworkType.SIGNET
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.keys.DescriptorPublicKeyMock
import build.wallet.bitcoin.keys.ExtendedPrivateKey
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.ImmatureCoinbaseUtxosError
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.app.AppSpendingPrivateKey
import build.wallet.bitkey.app.AppSpendingPublicKey
import build.wallet.bitkey.f8e.F8eSpendingKeyset
import build.wallet.bitkey.f8e.F8eSpendingPublicKey
import build.wallet.bitkey.hardware.HwSpendingPublicKey
import build.wallet.bitkey.keybox.KeyboxMock
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.chaincode.delegation.ChaincodeDelegationError
import build.wallet.chaincode.delegation.ChaincodeDelegationTweakServiceFake
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.recovery.LegacyRemoteKeyset
import build.wallet.f8e.recovery.ListKeysetsF8eClientMock
import build.wallet.f8e.recovery.ListKeysetsResponse
import build.wallet.f8e.recovery.PrivateMultisigRemoteKeyset
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagServiceFake
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.feature.flags.SweepKeysetReconciliationFeatureFlag
import build.wallet.feature.flags.SweepPerCoinFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.keybox.KeyboxDaoMock
import build.wallet.keybox.wallet.AppSpendingWalletProviderMock
import build.wallet.keybox.wallet.KeysetWalletProviderMock
import build.wallet.ktor.result.HttpError
import build.wallet.money.BitcoinMoney
import build.wallet.notifications.RegisterWatchAddressContext
import build.wallet.notifications.RegisterWatchAddressProcessor
import build.wallet.platform.random.UuidGeneratorFake
import build.wallet.queueprocessor.Processor
import build.wallet.queueprocessor.ProcessorMock
import build.wallet.recovery.DescriptorBackupServiceFake
import build.wallet.recovery.sweep.SweepGenerator.SweepGeneratorError
import build.wallet.recovery.sweep.SweepGenerator.SweepGeneratorError.BdkFailedToCreatePsbt
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOkOfType
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

// Large end-to-end coverage for sweep generation; splitting would hurt cohesion.
@Suppress("LargeClass")
class SweepGeneratorImplTests : FunSpec({
  val destinationAddress = "bc1zw508d6qejxtdg4y5r3zarvaryvaxxpcs"
  val psbtMock = PsbtMock.copy(fee = Fee(BitcoinMoney.btc(BigDecimal.TEN)))
  val activeKeyset =
    SpendingKeyset(
      localId = "active",
      f8eSpendingKeyset =
        F8eSpendingKeyset(
          keysetId = "active-serverId",
          spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-active")),
          privateWalletRootXpub = null
        ),
      networkType = SIGNET,
      appKey = AppSpendingPublicKey(DescriptorPublicKeyMock("app-dpub-active")),
      hardwareKey =
        HwSpendingPublicKey(
          DescriptorPublicKeyMock("hw-dpub-active", fingerprint = "deadbeef")
        )
    )
  val activeKeybox =
    KeyboxMock.copy(activeSpendingKeyset = activeKeyset, keysets = listOf(activeKeyset))

  val lostAppKeyset1 =
    SpendingKeyset(
      localId = "keyset-lost-app-1",
      f8eSpendingKeyset =
        F8eSpendingKeyset(
          keysetId = "keyset-lost-app-server-1",
          spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-1")),
          privateWalletRootXpub = null
        ),
      networkType = SIGNET,
      appKey = AppSpendingPublicKey(DescriptorPublicKeyMock("app-dpub-1")),
      hardwareKey =
        HwSpendingPublicKey(
          DescriptorPublicKeyMock("hw-dpub-1", fingerprint = "deadbeef")
        )
    )

  val lostAppKeyset2 =
    SpendingKeyset(
      localId = "keyset-lost-app-2",
      f8eSpendingKeyset =
        F8eSpendingKeyset(
          keysetId = "keyset-lost-app-server-2",
          spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-1")),
          privateWalletRootXpub = null
        ),
      networkType = SIGNET,
      appKey = AppSpendingPublicKey(DescriptorPublicKeyMock("app-dpub-2")),
      hardwareKey =
        HwSpendingPublicKey(
          DescriptorPublicKeyMock("hw-dpub-2", fingerprint = "deadbeef")
        )
    )

  val lostHwKeyset1 =
    SpendingKeyset(
      localId = "keyset-lost-hw-1",
      f8eSpendingKeyset =
        F8eSpendingKeyset(
          keysetId = "keyset-lost-hw-server-1",
          spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-3")),
          privateWalletRootXpub = null
        ),
      networkType = SIGNET,
      appKey = AppSpendingPublicKey(DescriptorPublicKeyMock("app-dpub-3")),
      hardwareKey =
        HwSpendingPublicKey(
          DescriptorPublicKeyMock("hw-dpub-3", fingerprint = "cafebabe")
        )
    )
  val lostHwKeyset2 =
    SpendingKeyset(
      localId = "keyset-lost-hw-2",
      f8eSpendingKeyset =
        F8eSpendingKeyset(
          keysetId = "keyset-lost-hw-server-2",
          spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-4")),
          privateWalletRootXpub = null
        ),
      networkType = SIGNET,
      appKey = AppSpendingPublicKey(DescriptorPublicKeyMock("app-dpub-4")),
      hardwareKey =
        HwSpendingPublicKey(
          DescriptorPublicKeyMock("hw-dpub-4", fingerprint = "cafebabe")
        )
    )

  val lostBothKeyset =
    SpendingKeyset(
      localId = "keyset-lost-both",
      f8eSpendingKeyset =
        F8eSpendingKeyset(
          keysetId = "keyset-lost-both-server-2",
          spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-5")),
          privateWalletRootXpub = null
        ),
      networkType = SIGNET,
      appKey = AppSpendingPublicKey(DescriptorPublicKeyMock("app-dpub-5")),
      hardwareKey =
        HwSpendingPublicKey(
          DescriptorPublicKeyMock("[cafebabe/84'/0'/2']xpub-5/*")
        )
    )

  // W3 upgrade fixtures: old W1 keyset with "cafebabe" fingerprint (from lostHwKeyset1)
  val oldW1Keyset = lostHwKeyset1.copy(
    f8eSpendingKeyset = F8eSpendingKeyset(
      keysetId = "old-w1-keyset-server",
      spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-old-w1")),
      privateWalletRootXpub = null
    )
  )
  val keyboxWithOldW1 = activeKeybox.copy(keysets = listOf(activeKeyset, oldW1Keyset))

  val keyboxDao = KeyboxDaoMock(turbines::create, defaultActiveKeybox = activeKeybox)

  // All keyset mocks
  val keysets =
    listOf(
      activeKeyset,
      lostAppKeyset1,
      lostAppKeyset2,
      lostHwKeyset1,
      lostHwKeyset2,
      lostBothKeyset,
      PrivateSpendingKeysetMock
    )

  // Create a SpendingWalletMock for each keyset
  // TODO(W-4257): create and use WatchingWalletMock
  val wallets =
    keysets.associate {
      it.localId to SpendingWalletMock(turbines::create, it.localId)
    }

  val walletsByF8eKeysetId =
    keysets.associate { keyset ->
      keyset.f8eSpendingKeyset.keysetId to wallets.getValue(keyset.localId)
    }

  val keysetWalletProvider = KeysetWalletProviderMock(wallets, walletsByF8eKeysetId)
  val listKeysetsF8eClient = ListKeysetsF8eClientMock()
  val appPrivateKeyDao = AppPrivateKeyDaoFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val bdk2FeatureFlag = Bdk2FeatureFlag(featureFlagDao)
  val sweepKeysetReconciliationFeatureFlag = SweepKeysetReconciliationFeatureFlag(featureFlagDao)
  val sweepPerCoinFeatureFlag = SweepPerCoinFeatureFlag(featureFlagDao)
  val appSpendingWalletProvider = AppSpendingWalletProviderMock(wallets.getValue(activeKeyset.localId))
  val bdk2DestinationWallet = SpendingWalletMock(turbines::create, "bdk2-destination")
  val featureFlagService = FeatureFlagServiceFake()
  val processorMock = ProcessorMock<RegisterWatchAddressContext>(turbines::create)
  val registerWatchAddressProcessor = object :
    RegisterWatchAddressProcessor,
    Processor<RegisterWatchAddressContext> by processorMock {}
  val uuidGenerator = UuidGeneratorFake()
  val chaincodeDelegationTweakService = ChaincodeDelegationTweakServiceFake()
  val descriptorBackupService = DescriptorBackupServiceFake()
  val sweepGenerator = SweepGeneratorImpl(
    listKeysetsF8eClient = listKeysetsF8eClient,
    bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock(),
    keysetWalletProvider = keysetWalletProvider,
    appPrivateKeyDao = appPrivateKeyDao,
    registerWatchAddressProcessor = registerWatchAddressProcessor,
    uuidGenerator = uuidGenerator,
    chaincodeDelegationTweakService = chaincodeDelegationTweakService,
    descriptorBackupService = descriptorBackupService,
    appSpendingWalletProvider = appSpendingWalletProvider,
    bdk2FeatureFlag = bdk2FeatureFlag,
    sweepKeysetReconciliationFeatureFlag = sweepKeysetReconciliationFeatureFlag,
    sweepPerCoinFeatureFlag = sweepPerCoinFeatureFlag,
    featureFlagService = featureFlagService
  )

  beforeEach {
    keyboxDao.reset()
    listKeysetsF8eClient.reset()
    chaincodeDelegationTweakService.reset()
    descriptorBackupService.reset()
    featureFlagDao.reset()
    // Resetting the dao does not clear a flag's in-memory value, so reset explicitly to stop
    // flag state leaking into subsequent tests.
    sweepKeysetReconciliationFeatureFlag.setFlagValue(false)
    sweepPerCoinFeatureFlag.setFlagValue(false)
    bdk2FeatureFlag.setFlagValue(false)
    bdk2FeatureFlag.initializeFromDao()
    featureFlagService.flagsInitialized.value = true
    appSpendingWalletProvider.spendingWallet = wallets.getValue(activeKeyset.localId)
    bdk2DestinationWallet.reset()

    appPrivateKeyDao.reset()
    appPrivateKeyDao.appSpendingKeys[lostHwKeyset1.appKey] = AppSpendingPrivateKey(
      ExtendedPrivateKey(lostHwKeyset1.appKey.key.xpub, "mnemonic")
    )
    appPrivateKeyDao.appSpendingKeys[lostHwKeyset2.appKey] = AppSpendingPrivateKey(
      ExtendedPrivateKey(lostHwKeyset2.appKey.key.xpub, "mnemonic")
    )

    processorMock.reset()
    processorMock.processBatchReturnValues = listOf(Ok(Unit), Ok(Unit))

    wallets.values.forEach { wallet ->
      wallet.reset()
      // Sources are checked for funds after their scan, before a destination address is revealed.
      wallet.balanceFlow.value = BitcoinBalanceFake
    }
  }

  test("lost app recovery - single keyset - success") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostAppKeyset1)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result =
      sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()
    result.shouldHaveSize(1)
    result.first()
      .shouldBe(
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.HardwareAndServer,
          lostAppKeyset1,
          destinationAddress
        )
      )
    // single address to watch
    processorMock.processBatchCalls.awaitItem()
      .shouldBe(
        listOf(
          RegisterWatchAddressContext(
            address = BitcoinAddress(address = destinationAddress),
            f8eSpendingKeyset = F8eSpendingKeyset(
              keysetId = "active-serverId",
              spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-active")),
              privateWalletRootXpub = null
            ),
            accountId = "server-id",
            f8eEnvironment = F8eEnvironment.Development
          )
        )
      )

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
  }

  test("full scans old keysets") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>().shouldHaveSize(1)

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("a failed full scan of an old keyset fails the sweep rather than finding nothing") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    wallets.getValue(lostAppKeyset1.localId).fullScanResult = Err(Error("scan failed"))

    sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeErrOfType<SweepGeneratorError.ErrorSyncingSpendingWallet>()

    // No destination address is registered for a sweep that never got past the scan.
    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("an empty old keyset doesn't reveal or register a destination address") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    wallets.getValue(lostAppKeyset1.localId).balanceFlow.value = BitcoinBalance.ZeroBalance
    // Fails the sweep if the destination wallet is asked for an address.
    wallets.getValue(activeKeyset.localId).newAddressResult = Err(Generic(Exception("revealed"), null))

    sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()
      .shouldBeEmpty()

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("with BDK2, takes the destination from the active app spending wallet") {
    bdk2FeatureFlag.setFlagValue(true)
    // BDK2 is update-on-launch, so a new value only takes effect once re-read from the dao.
    bdk2FeatureFlag.initializeFromDao()
    val bdk2DestinationAddress = BitcoinAddress("bc1qbdk2destination")
    bdk2DestinationWallet.newAddressResult = Ok(bdk2DestinationAddress)
    appSpendingWalletProvider.spendingWallet = bdk2DestinationWallet
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()
      .single().destinationAddress.shouldBe(bdk2DestinationAddress.address)

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("waits for feature flags to load before picking the destination wallet") {
    // Until flags load at launch, the flag reads its default even if BDK2 is enabled.
    featureFlagService.flagsInitialized.value = false
    val bdk2DestinationAddress = BitcoinAddress("bc1qbdk2destination")
    bdk2DestinationWallet.newAddressResult = Ok(bdk2DestinationAddress)
    appSpendingWalletProvider.spendingWallet = bdk2DestinationWallet
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    coroutineScope {
      val sweep = async(start = CoroutineStart.UNDISPATCHED) {
        sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
      }
      sweep.isCompleted.shouldBeFalse()

      bdk2FeatureFlag.setFlagValue(true)
      bdk2FeatureFlag.initializeFromDao()
      featureFlagService.flagsInitialized.value = true

      sweep.await()
        .shouldBeOkOfType<List<SweepPsbt>>()
        .single().destinationAddress.shouldBe(bdk2DestinationAddress.address)
    }

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("lost app recovery - multiple keysets - success") {
    val keyboxWithLostAppKeysets = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostAppKeyset1, lostAppKeyset2)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset2.localId).createPsbtResult = Ok(psbtMock)

    val result =
      sweepGenerator.generateSweep(keyboxWithLostAppKeysets, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()
    result.shouldHaveSize(2)
    result.shouldBe(
      listOf(
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.HardwareAndServer,
          lostAppKeyset1,
          destinationAddress
        ),
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.HardwareAndServer,
          lostAppKeyset2,
          destinationAddress
        )
      )
    )

    // two addresses to watch
    processorMock.processBatchCalls.awaitItem()
      .shouldBe(
        listOf(
          RegisterWatchAddressContext(
            address = BitcoinAddress(address = destinationAddress),
            f8eSpendingKeyset = F8eSpendingKeyset(
              keysetId = "active-serverId",
              spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-active")),
              privateWalletRootXpub = null
            ),
            accountId = "server-id",
            f8eEnvironment = F8eEnvironment.Development
          )
        )
      )
    processorMock.processBatchCalls.awaitItem()
      .shouldBe(
        listOf(
          RegisterWatchAddressContext(
            address = BitcoinAddress(address = destinationAddress),
            f8eSpendingKeyset = F8eSpendingKeyset(
              keysetId = "active-serverId",
              spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-active")),
              privateWalletRootXpub = null
            ),
            accountId = "server-id",
            f8eEnvironment = F8eEnvironment.Development
          )
        )
      )

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
    wallets.getValue(lostAppKeyset2.localId).syncCalls.awaitItem()
  }

  test("destination spending address generation failed") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostAppKeyset1)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(activeKeyset.localId).newAddressResult =
      Err(Generic(Exception("Dang."), null))
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeErrOfType<SweepGeneratorError.FailedToGenerateDestinationAddress>()

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
  }

  test("lost hardware recovery") {
    val keyboxWithLostHwKeysets = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostHwKeyset1, lostHwKeyset2)
    )

    val result =
      sweepGenerator.generateSweep(keyboxWithLostHwKeysets, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()
    result.shouldHaveSize(2)
    result.shouldBe(
      listOf(
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.AppAndServer,
          lostHwKeyset1,
          destinationAddress
        ),
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.AppAndServer,
          lostHwKeyset2,
          destinationAddress
        )
      )
    )
    // two addresses to watch
    processorMock.processBatchCalls.awaitItem()
    processorMock.processBatchCalls.awaitItem()

    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
    wallets.getValue(lostHwKeyset2.localId).syncCalls.awaitItem()
  }

  test("backfills legacy keysets missing from an authoritative local keybox") {
    // Regression: a recovery can write an authoritative keybox that omits a previously active
    // keyset. Funds left on it were invisible to sweep detection, so no transfer prompt appeared.
    sweepKeysetReconciliationFeatureFlag.setFlagValue(true)
    val keyboxMissingLegacyKeyset = activeKeybox.copy(
      canUseKeyboxKeysets = true,
      keysets = listOf(activeKeyset)
    )

    listKeysetsF8eClient.result = Ok(
      ListKeysetsResponse(
        keysets = listOf(
          LegacyRemoteKeyset(
            keysetId = lostAppKeyset2.f8eSpendingKeyset.keysetId,
            networkType = lostAppKeyset2.networkType.name,
            appDescriptor = lostAppKeyset2.appKey.key.dpub,
            hardwareDescriptor = lostAppKeyset2.hardwareKey.key.dpub,
            serverDescriptor = lostAppKeyset2.f8eSpendingKeyset.spendingPublicKey.key.dpub
          )
        ),
        wrappedSsek = null,
        descriptorBackups = emptyList(),
        activeKeysetId = activeKeyset.f8eSpendingKeyset.keysetId
      )
    )
    wallets.getValue(lostAppKeyset2.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator
      .generateSweep(keyboxMissingLegacyKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.single().sourceKeyset.f8eSpendingKeyset.keysetId
      .shouldBe(lostAppKeyset2.f8eSpendingKeyset.keysetId)

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostAppKeyset2.localId).syncCalls.awaitItem()
  }

  test("does not backfill the server active keyset when local and server active ids disagree") {
    // Candidate selection only excludes the *local* active keyset. If the server active keyset were
    // backfilled while the two disagree, it would be treated as inactive and swept -- moving funds
    // out of the real active wallet into the stale local one.
    sweepKeysetReconciliationFeatureFlag.setFlagValue(true)
    val keyboxWithStaleActive = activeKeybox.copy(
      canUseKeyboxKeysets = true,
      keysets = listOf(activeKeyset)
    )

    listKeysetsF8eClient.result = Ok(
      ListKeysetsResponse(
        keysets = listOf(
          LegacyRemoteKeyset(
            keysetId = lostAppKeyset2.f8eSpendingKeyset.keysetId,
            networkType = lostAppKeyset2.networkType.name,
            appDescriptor = lostAppKeyset2.appKey.key.dpub,
            hardwareDescriptor = lostAppKeyset2.hardwareKey.key.dpub,
            serverDescriptor = lostAppKeyset2.f8eSpendingKeyset.spendingPublicKey.key.dpub
          )
        ),
        wrappedSsek = null,
        descriptorBackups = emptyList(),
        // Server considers the missing keyset active; local still points at activeKeyset.
        activeKeysetId = lostAppKeyset2.f8eSpendingKeyset.keysetId
      )
    )

    val result = sweepGenerator
      .generateSweep(keyboxWithStaleActive, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldBeEmpty()
  }

  test("falls back to local keysets when f8e reconciliation fails") {
    // Backfill is best-effort: a listKeysets failure must not break sweep generation for the
    // local keysets we can already sign for.
    sweepKeysetReconciliationFeatureFlag.setFlagValue(true)
    val keyboxWithLostHwKeyset = activeKeybox.copy(
      canUseKeyboxKeysets = true,
      keysets = listOf(activeKeyset, lostHwKeyset1)
    )
    listKeysetsF8eClient.result = Err(HttpError.NetworkError(Throwable("no network")))
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator
      .generateSweep(keyboxWithLostHwKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.single().sourceKeyset.f8eSpendingKeyset.keysetId
      .shouldBe(lostHwKeyset1.f8eSpendingKeyset.keysetId)

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("does not backfill private keysets missing from local keybox") {
    // Private keysets cannot be rebuilt from server data (the chaincode never leaves the client),
    // so they must not be fabricated into the sweep list -- only reported.
    sweepKeysetReconciliationFeatureFlag.setFlagValue(true)
    val keyboxMissingPrivateKeyset = activeKeybox.copy(
      canUseKeyboxKeysets = true,
      keysets = listOf(activeKeyset)
    )

    listKeysetsF8eClient.result = Ok(
      ListKeysetsResponse(
        keysets = listOf(
          PrivateMultisigRemoteKeyset(
            keysetId = "missing-private-keyset",
            networkType = "SIGNET",
            appPublicKey = lostAppKeyset2.appKey.key.dpub,
            hardwarePublicKey = lostAppKeyset2.hardwareKey.key.dpub,
            serverPublicKey = lostAppKeyset2.f8eSpendingKeyset.spendingPublicKey.key.dpub
          )
        ),
        wrappedSsek = null,
        descriptorBackups = emptyList(),
        activeKeysetId = activeKeyset.f8eSpendingKeyset.keysetId
      )
    )

    val result = sweepGenerator
      .generateSweep(keyboxMissingPrivateKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldBeEmpty()
  }

  test("no signable keysets - lost both") {
    val keyboxWithLostBothKeyset = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostBothKeyset)
    )

    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result =
      sweepGenerator.generateSweep(keyboxWithLostBothKeyset, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()
    result.shouldBeEmpty()
  }



  test("some signable keysets") {
    val keyboxWithMixedKeysets = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostBothKeyset, lostAppKeyset1, lostHwKeyset1)
    )

    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result =
      sweepGenerator.generateSweep(keyboxWithMixedKeysets, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()
    result.shouldBe(
      listOf(
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.HardwareAndServer,
          lostAppKeyset1,
          destinationAddress
        ),
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.AppAndServer,
          lostHwKeyset1,
          destinationAddress
        )
      )
    )
    // two addresses to watch
    processorMock.processBatchCalls.awaitItem()
    processorMock.processBatchCalls.awaitItem()

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("insufficient balance for one keyset should skip the keyset") {
    val keyboxWithLostHwKeysets = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostHwKeyset1, lostHwKeyset2)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult =
      Err(InsufficientFunds(Exception("too poor"), null))
    wallets.getValue(lostHwKeyset2.localId).createPsbtResult = Ok(psbtMock)

    sweepGenerator.generateSweep(keyboxWithLostHwKeysets, sweepContext = SweepContext.InactiveWallet)
      .shouldBe(
        Ok(
          listOf(
            SweepPsbt(
              psbtMock,
              SweepSignaturePlan.AppAndServer,
              lostHwKeyset2,
              destinationAddress
            )
          )
        )
      )
    // Only the keyset that could fund a sweep registers an address to watch.
    processorMock.processBatchCalls.awaitItem()
    processorMock.processBatchCalls.expectNoEvents()

    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
    wallets.getValue(lostHwKeyset2.localId).syncCalls.awaitItem()
  }

  test("an old keyset holding dust doesn't reveal or register a destination address") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    val dustWallet = wallets.getValue(lostAppKeyset1.localId)
    dustWallet.balanceFlow.value = BitcoinBalanceFake(confirmed = BitcoinMoney.sats(100))
    dustWallet.createPsbtResult = Err(InsufficientFunds(Exception("too poor"), null))
    // Fails the sweep if the destination wallet is asked for an address.
    wallets.getValue(activeKeyset.localId).newAddressResult = Err(Generic(Exception("revealed"), null))

    sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()
      .shouldBeEmpty()

    processorMock.processBatchCalls.expectNoEvents()
    dustWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("a funded old keyset sweeps to the newly revealed address, not the probed one") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    val probedAddress = BitcoinAddress("bc1qprobed")
    val revealedAddress = BitcoinAddress("bc1qrevealed")
    val destinationWallet = wallets.getValue(activeKeyset.localId)
    destinationWallet.peekAddressResult = Ok(probedAddress)
    destinationWallet.newAddressResult = Ok(revealedAddress)
    val sourceWallet = wallets.getValue(lostAppKeyset1.localId)
    sourceWallet.createPsbtResults[probedAddress] = Ok(psbtMock.copy(id = "probe"))
    sourceWallet.createPsbtResults[revealedAddress] = Ok(psbtMock)

    sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
      .shouldBe(
        Ok(
          listOf(
            SweepPsbt(
              psbtMock,
              SweepSignaturePlan.HardwareAndServer,
              lostAppKeyset1,
              revealedAddress.address
            )
          )
        )
      )

    processorMock.processBatchCalls.awaitItem().shouldBe(
      listOf(
        RegisterWatchAddressContext(
          address = revealedAddress,
          f8eSpendingKeyset = activeKeyset.f8eSpendingKeyset,
          accountId = activeKeybox.fullAccountId.serverId,
          f8eEnvironment = activeKeybox.config.f8eEnvironment
        )
      )
    )
    sourceWallet.syncCalls.awaitItem()
  }

  context("sweep per coin") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    val script = object : BdkScript {
      override val rawOutputScript: List<UByte> = emptyList()
    }

    fun utxo(index: UInt) =
      BdkUtxo(
        outPoint = BdkOutPoint(txid = "txid", vout = index),
        txOut = BdkTxOut(value = 10_000u, scriptPubkey = script),
        isSpent = false
      )

    fun selection(utxo: BdkUtxo) =
      CoinSelectionStrategy.ManuallySelected(setOf(utxo.outPoint), includeFrozen = true)

    test("flag off - one psbt for the keyset that spends every coin, frozen ones included") {
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u), utxo(2u))
      wallet.createPsbtResult = Ok(psbtMock)

      sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBeOkOfType<List<SweepPsbt>>()
        .shouldHaveSize(1)

      wallet.createPsbtCoinSelectionStrategies.shouldContainExactly(CoinSelectionStrategy.IncludeFrozen)

      processorMock.processBatchCalls.awaitItem()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - one psbt per coin, each spending exactly that coin, frozen ones included") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val coins = listOf(utxo(0u), utxo(1u), utxo(2u))
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = coins
      wallet.createPsbtResult = Ok(psbtMock)

      val result = sweepGenerator
        .generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBeOkOfType<List<SweepPsbt>>()

      result.shouldHaveSize(3)
      result.forEach {
        it.sourceKeyset.shouldBe(lostAppKeyset1)
        it.signaturePlan.shouldBe(SweepSignaturePlan.HardwareAndServer)
        it.destinationAddress.shouldBe(destinationAddress)
      }
      wallet.createPsbtCoinSelectionStrategies.shouldContainExactly(coins.map(::selection))

      // The mock reveals the same address for every coin, so it's registered once.
      processorMock.processBatchCalls.awaitItem()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - a legacy destination gets a new address for each coin, with its index and fee rate") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val addresses = listOf(
        BitcoinAddressInfo(BitcoinAddress("bc1qcoin0"), index = 7u),
        BitcoinAddressInfo(BitcoinAddress("bc1qcoin1"), index = 8u)
      )
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u))
      wallet.createPsbtResult = Ok(psbtMock)
      wallets.getValue(activeKeyset.localId).newAddressInfoResults += addresses.map { Ok(it) }

      val result = sweepGenerator
        .generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBeOkOfType<List<SweepPsbt>>()

      result.map { it.destinationAddress }.shouldBe(addresses.map { it.address.address })
      result.map { it.destinationAddressIndex }.shouldBe(listOf(7u, 8u))
      result.map { it.feeRate }.shouldBe(listOf(FeeRate.Fallback, FeeRate.Fallback))

      // Every address is registered with the server in one call.
      processorMock.processBatchCalls.awaitItem()
        .shouldBeInstanceOf<List<RegisterWatchAddressContext>>()
        .map { it.address }
        .shouldContainExactly(addresses.map { it.address })
      wallet.syncCalls.awaitItem()
    }

    test("flag on - a legacy destination pays reserved addresses first, and registers them again") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val reserved = BitcoinAddressInfo(BitcoinAddress("bc1qreserved"), index = 3u)
      val revealed = BitcoinAddressInfo(BitcoinAddress("bc1qrevealed"), index = 9u)
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u))
      wallet.createPsbtResult = Ok(psbtMock)
      wallets.getValue(activeKeyset.localId).newAddressInfoResults += Ok(revealed)

      val result = sweepGenerator
        .generateSweep(
          keyboxWithLostAppKeyset,
          sweepContext = SweepContext.InactiveWallet,
          reservedAddresses = listOf(reserved)
        )
        .shouldBeOkOfType<List<SweepPsbt>>()

      result.map { it.destinationAddress to it.destinationAddressIndex }
        .shouldBe(listOf("bc1qreserved" to 3u, "bc1qrevealed" to 9u))

      // The reserved address is registered again, in case registering it failed the first time.
      processorMock.processBatchCalls.awaitItem()
        .shouldBeInstanceOf<List<RegisterWatchAddressContext>>()
        .map { it.address }
        .shouldContainExactly(reserved.address, revealed.address)
      wallet.syncCalls.awaitItem()
    }

    test("flag on - a failed scan of a later keyset reveals no address, so the retry gets the same ones") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val addresses = listOf(
        BitcoinAddressInfo(BitcoinAddress("bc1qcoin0"), index = 7u),
        BitcoinAddressInfo(BitcoinAddress("bc1qcoin1"), index = 8u)
      )
      val keybox = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1, lostAppKeyset2))
      val firstWallet = wallets.getValue(lostAppKeyset1.localId)
      firstWallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u))
      firstWallet.createPsbtResult = Ok(psbtMock)
      val secondWallet = wallets.getValue(lostAppKeyset2.localId)
      secondWallet.fullScanResult = Err(Error("scan failed"))
      val destinationWallet = wallets.getValue(activeKeyset.localId)
      destinationWallet.newAddressInfoResults += addresses.map { Ok(it) }

      sweepGenerator.generateSweep(keybox, sweepContext = SweepContext.InactiveWallet)
        .shouldBeErrOfType<SweepGeneratorError.ErrorSyncingSpendingWallet>()

      destinationWallet.newAddressInfoResults.shouldHaveSize(2)
      firstWallet.syncCalls.awaitItem()
      secondWallet.syncCalls.awaitItem()

      secondWallet.fullScanResult = Ok(Unit)
      secondWallet.balanceFlow.value = BitcoinBalance.ZeroBalance
      sweepGenerator.generateSweep(keybox, sweepContext = SweepContext.InactiveWallet)
        .shouldBeOkOfType<List<SweepPsbt>>()
        .map { it.destinationAddressIndex }
        .shouldBe(listOf(7u, 8u))

      processorMock.processBatchCalls.awaitItem()
        .shouldBeInstanceOf<List<RegisterWatchAddressContext>>()
        .map { it.address }
        .shouldContainExactly(addresses.map { it.address })
      firstWallet.syncCalls.awaitItem()
      secondWallet.syncCalls.awaitItem()
    }

    test("flag on - a private destination stays on /0/0 for every coin and ignores reserved addresses") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val privateActiveKeyset = activeKeyset.copy(
        f8eSpendingKeyset = activeKeyset.f8eSpendingKeyset.copy(privateWalletRootXpub = "xpub-private-root")
      )
      val keybox = activeKeybox.copy(
        activeSpendingKeyset = privateActiveKeyset,
        keysets = listOf(privateActiveKeyset, lostAppKeyset1)
      )
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u))
      wallet.createPsbtResult = Ok(psbtMock)

      val result = sweepGenerator
        .generateSweep(
          keybox,
          sweepContext = SweepContext.InactiveWallet,
          reservedAddresses = listOf(BitcoinAddressInfo(BitcoinAddress("bc1qreserved"), index = 3u))
        )
        .shouldBeOkOfType<List<SweepPsbt>>()

      result.map { it.destinationAddress to it.destinationAddressIndex }
        .shouldBe(List(2) { someBitcoinAddress.address to 0u })

      processorMock.processBatchCalls.awaitItem()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - skips spent coins") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u).copy(isSpent = true))
      wallet.createPsbtResult = Ok(psbtMock)

      sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBeOkOfType<List<SweepPsbt>>()
        .shouldHaveSize(1)

      wallet.createPsbtCoinSelectionStrategies.shouldContainExactly(selection(utxo(0u)))

      processorMock.processBatchCalls.awaitItem()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - leaves out excluded coins and reveals no address for them") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u), utxo(2u))
      wallet.createPsbtResult = Ok(psbtMock)
      val destinationWallet = wallets.getValue(activeKeyset.localId)
      destinationWallet.newAddressInfoResults += List(3) { index ->
        Ok(BitcoinAddressInfo(BitcoinAddress("bc1qcoin$index"), index = index.toUInt()))
      }

      sweepGenerator
        .generateSweep(
          keyboxWithLostAppKeyset,
          sweepContext = SweepContext.InactiveWallet,
          excludedOutPoints = setOf(utxo(1u).outPoint)
        )
        .shouldBeOkOfType<List<SweepPsbt>>()
        .map { it.destinationAddressIndex }
        .shouldBe(listOf(0u, 1u))

      wallet.createPsbtCoinSelectionStrategies.toSet()
        .shouldContainExactly(selection(utxo(0u)), selection(utxo(2u)))
      destinationWallet.newAddressInfoResults.shouldHaveSize(1)
      processorMock.processBatchCalls.awaitItem()
        .shouldBeInstanceOf<List<RegisterWatchAddressContext>>()
        .map { it.address.address }
        .shouldContainExactly("bc1qcoin0", "bc1qcoin1")
      wallet.syncCalls.awaitItem()
    }

    test("flag on - a keyset whose coins are all excluded reveals no address") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val coins = listOf(utxo(0u), utxo(1u))
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = coins
      wallet.createPsbtResult = Ok(psbtMock)
      val destinationWallet = wallets.getValue(activeKeyset.localId)
      destinationWallet.newAddressInfoResults += Ok(BitcoinAddressInfo(BitcoinAddress("bc1qunused"), index = 7u))

      sweepGenerator
        .generateSweep(
          keyboxWithLostAppKeyset,
          sweepContext = SweepContext.InactiveWallet,
          excludedOutPoints = coins.map { it.outPoint }.toSet()
        )
        .shouldBeOkOfType<List<SweepPsbt>>()
        .shouldBeEmpty()

      destinationWallet.newAddressInfoResults.shouldHaveSize(1)
      wallet.syncCalls.awaitItem()
    }

    test("flag on - a pinned coin pays its pinned address, and only the other coin's is revealed") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val pinned = BitcoinAddressInfo(BitcoinAddress("bc1qpinned"), index = 4u)
      val revealed = BitcoinAddressInfo(BitcoinAddress("bc1qrevealed"), index = 9u)
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u))
      wallet.createPsbtResult = Ok(psbtMock)
      wallets.getValue(activeKeyset.localId).newAddressInfoResults += Ok(revealed)

      sweepGenerator
        .generateSweep(
          keyboxWithLostAppKeyset,
          sweepContext = SweepContext.InactiveWallet,
          pinnedAddresses = mapOf(utxo(0u).outPoint to pinned)
        )
        .shouldBeOkOfType<List<SweepPsbt>>()
        .map { it.destinationAddress to it.destinationAddressIndex }
        .shouldBe(listOf("bc1qpinned" to 4u, "bc1qrevealed" to 9u))

      processorMock.processBatchCalls.awaitItem()
        .shouldBeInstanceOf<List<RegisterWatchAddressContext>>()
        .map { it.address }
        .shouldContainExactly(pinned.address, revealed.address)
      wallet.syncCalls.awaitItem()
    }

    test("waits for feature flags to load before reading the per-coin flag") {
      featureFlagService.flagsInitialized.value = false
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u))
      wallet.createPsbtResult = Ok(psbtMock)

      coroutineScope {
        val sweep = async(start = CoroutineStart.UNDISPATCHED) {
          sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        }
        sweep.isCompleted.shouldBeFalse()

        sweepPerCoinFeatureFlag.setFlagValue(true)
        featureFlagService.flagsInitialized.value = true

        sweep.await().shouldBeOkOfType<List<SweepPsbt>>().shouldHaveSize(2)
      }

      processorMock.processBatchCalls.awaitItem()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - skips a dust coin and sweeps the rest") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val coins = listOf(utxo(0u), utxo(1u), utxo(2u))
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = coins
      wallet.createPsbtResult = Ok(psbtMock)
      wallet.createPsbtResultsByCoinSelectionStrategy[selection(coins[1])] =
        Err(InsufficientFunds(Exception("dust"), null))

      sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBeOkOfType<List<SweepPsbt>>()
        .shouldHaveSize(2)

      wallet.createPsbtCoinSelectionStrategies.shouldContainExactly(coins.map(::selection))

      processorMock.processBatchCalls.awaitItem()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - a keyset with only dust is skipped like an insufficient-funds keyset") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u), utxo(1u))
      wallet.createPsbtResult = Err(InsufficientFunds(Exception("dust"), null))

      sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBe(Ok(emptyList<SweepPsbt>()))

      processorMock.processBatchCalls.expectNoEvents()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - skips an immature coinbase coin and sweeps the spendable ones") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val coins = listOf(utxo(0u), utxo(1u), utxo(2u))
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = coins
      wallet.createPsbtResult = Ok(psbtMock)
      wallet.createPsbtResultsByCoinSelectionStrategy[selection(coins[1])] =
        Err(ImmatureCoinbaseUtxosError(setOf(coins[1].outPoint)))

      sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBeOkOfType<List<SweepPsbt>>()
        .shouldHaveSize(2)

      wallet.createPsbtCoinSelectionStrategies.shouldContainExactly(coins.map(::selection))

      // The destination address is still revealed and registered once.
      processorMock.processBatchCalls.awaitItem()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - a keyset with only immature coinbase coins is skipped") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val coins = listOf(utxo(0u), utxo(1u))
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = coins
      coins.forEach { coin ->
        wallet.createPsbtResultsByCoinSelectionStrategy[selection(coin)] =
          Err(ImmatureCoinbaseUtxosError(setOf(coin.outPoint)))
      }

      sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBe(Ok(emptyList<SweepPsbt>()))

      processorMock.processBatchCalls.expectNoEvents()
      wallet.syncCalls.awaitItem()
    }

    test("flag on - an immature coinbase coin on one keyset doesn't block another keyset") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val keyboxWithLostAppKeysets =
        activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1, lostAppKeyset2))
      val immatureWallet = wallets.getValue(lostAppKeyset1.localId)
      immatureWallet.unspentOutputsFlow.value = listOf(utxo(0u))
      immatureWallet.createPsbtResult = Err(ImmatureCoinbaseUtxosError(setOf(utxo(0u).outPoint)))
      val spendableWallet = wallets.getValue(lostAppKeyset2.localId)
      spendableWallet.unspentOutputsFlow.value = listOf(utxo(0u))
      spendableWallet.createPsbtResult = Ok(psbtMock)

      sweepGenerator.generateSweep(keyboxWithLostAppKeysets, sweepContext = SweepContext.InactiveWallet)
        .shouldBe(
          Ok(
            listOf(
              SweepPsbt(
                psbtMock,
                SweepSignaturePlan.HardwareAndServer,
                lostAppKeyset2,
                destinationAddress,
                destinationAddressIndex = 0u,
                feeRate = FeeRate.Fallback
              )
            )
          )
        )

      // Only the keyset with a spendable coin registers an address to watch.
      processorMock.processBatchCalls.awaitItem()
      processorMock.processBatchCalls.expectNoEvents()
      immatureWallet.syncCalls.awaitItem()
      spendableWallet.syncCalls.awaitItem()
    }

    test("flag on - other psbt errors still fail the sweep") {
      sweepPerCoinFeatureFlag.setFlagValue(true)
      val wallet = wallets.getValue(lostAppKeyset1.localId)
      wallet.unspentOutputsFlow.value = listOf(utxo(0u))
      wallet.createPsbtResult = Err(Generic(Exception("Dang."), null))

      sweepGenerator.generateSweep(keyboxWithLostAppKeyset, sweepContext = SweepContext.InactiveWallet)
        .shouldBeErrOfType<BdkFailedToCreatePsbt>()

      processorMock.processBatchCalls.expectNoEvents()
      wallet.syncCalls.awaitItem()
    }
  }

  test("psbt create failure for one keyset should fail all") {
    val keyboxWithLostHwKeysets = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostHwKeyset1, lostHwKeyset2)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult =
      Err(Generic(Exception("Dang."), null))
    wallets.getValue(lostHwKeyset2.localId).createPsbtResult = Ok(psbtMock)

    sweepGenerator.generateSweep(keyboxWithLostHwKeysets, sweepContext = SweepContext.InactiveWallet).shouldBeErrOfType<BdkFailedToCreatePsbt>()
    // The failing keyset is checked before a destination address is revealed, and the failure
    // stops the sweep before later keysets register one.
    processorMock.processBatchCalls.expectNoEvents()

    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("generateSweep falls back to F8e keysets when canUseKeyboxKeysets is false") {
    val keyboxWithoutLocalKeysets = activeKeybox.copy(
      canUseKeyboxKeysets = false,
      keysets = listOf(activeKeyset, lostAppKeyset1) // These local keysets should be ignored
    )

    val remoteKeysets = listOf(lostAppKeyset2, lostHwKeyset1).map { keyset ->
      LegacyRemoteKeyset(
        keysetId = keyset.f8eSpendingKeyset.keysetId,
        networkType = keyset.networkType.name,
        appDescriptor = keyset.appKey.key.dpub,
        hardwareDescriptor = keyset.hardwareKey.key.dpub,
        serverDescriptor = keyset.f8eSpendingKeyset.spendingPublicKey.key.dpub
      )
    }

    listKeysetsF8eClient.result = Ok(
      ListKeysetsResponse(
        keysets = remoteKeysets,
        wrappedSsek = null,
        descriptorBackups = emptyList(),
        activeKeysetId = activeKeyset.f8eSpendingKeyset.keysetId
      )
    )

    wallets.getValue(lostAppKeyset2.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result =
      sweepGenerator.generateSweep(keyboxWithoutLocalKeysets, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()

    // Should have 2 sweep PSBTs from F8e keysets
    result.shouldHaveSize(2)
    result.forEach { sweep ->
      sweep.psbt shouldBe psbtMock
      sweep.destinationAddress shouldBe destinationAddress
    }
    result.map { it.sourceKeyset.f8eSpendingKeyset.keysetId to it.signaturePlan }
      .shouldContainExactly(
        "keyset-lost-app-server-2" to SweepSignaturePlan.HardwareAndServer,
        "keyset-lost-hw-server-1" to SweepSignaturePlan.AppAndServer
      )

    // two addresses to watch
    processorMock.processBatchCalls.awaitItem()
    processorMock.processBatchCalls.awaitItem()

    wallets.getValue(lostAppKeyset2.localId).syncCalls.awaitItem()
    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("generateSweep filters out PrivateMultisigRemoteKeyset from F8e response") {
    val keyboxWithoutLocalKeysets = activeKeybox.copy(
      canUseKeyboxKeysets = false,
      keysets = listOf(activeKeyset)
    )

    val legacyKeyset = LegacyRemoteKeyset(
      keysetId = lostAppKeyset1.f8eSpendingKeyset.keysetId,
      networkType = lostAppKeyset1.networkType.name,
      appDescriptor = lostAppKeyset1.appKey.key.dpub,
      hardwareDescriptor = lostAppKeyset1.hardwareKey.key.dpub,
      serverDescriptor = lostAppKeyset1.f8eSpendingKeyset.spendingPublicKey.key.dpub
    )

    val privateKeyset = PrivateMultisigRemoteKeyset(
      keysetId = "keyset-private-orphaned",
      networkType = "SIGNET",
      appPublicKey = "app-pub-key",
      hardwarePublicKey = "hw-pub-key",
      serverPublicKey = "server-pub-key"
    )

    listKeysetsF8eClient.result = Ok(
      ListKeysetsResponse(
        keysets = listOf(legacyKeyset, privateKeyset),
        wrappedSsek = null,
        descriptorBackups = emptyList(),
        activeKeysetId = activeKeyset.f8eSpendingKeyset.keysetId
      )
    )

    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result =
      sweepGenerator.generateSweep(keyboxWithoutLocalKeysets, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()

    // Only the legacy keyset should produce a sweep PSBT; the private keyset is filtered out
    result.shouldHaveSize(1)
    result.first().sourceKeyset.f8eSpendingKeyset.keysetId shouldBe "keyset-lost-app-server-1"

    processorMock.processBatchCalls.awaitItem()

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
  }

  test("uses revealAddress(0u) for private wallet destination keyset") {
    val peekedAddress = BitcoinAddress("bc1qpeek0000000000000000000000000000000000")
    val privateActiveKeyset = activeKeyset.copy(
      f8eSpendingKeyset = activeKeyset.f8eSpendingKeyset.copy(
        privateWalletRootXpub = "xpub-private-root"
      )
    )
    val keyboxWithPrivateDestination = activeKeybox.copy(
      activeSpendingKeyset = privateActiveKeyset,
      keysets = listOf(privateActiveKeyset, lostAppKeyset1)
    )

    // Configure the private active keyset wallet to return a specific peeked address
    wallets.getValue(privateActiveKeyset.localId).revealAddressResult = Ok(peekedAddress)
    wallets.getValue(privateActiveKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(keyboxWithPrivateDestination, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.first().destinationAddress.shouldBe(peekedAddress.address)

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()

    processorMock.processBatchCalls.awaitItem()
  }

  test("private-to-private sweep applies tweaks correctly") {
    val tweakedPsbtBase64 = "tweaked-psbt-base64"

    // Create source private keyset
    val sourcePrivateKeyset = lostAppKeyset1.copy(
      f8eSpendingKeyset = lostAppKeyset1.f8eSpendingKeyset.copy(
        privateWalletRootXpub = "xpub-source-private-root"
      )
    )

    // Create destination private keyset
    val destPrivateKeyset = activeKeyset.copy(
      f8eSpendingKeyset = activeKeyset.f8eSpendingKeyset.copy(
        privateWalletRootXpub = "xpub-dest-private-root"
      )
    )

    val keyboxWithPrivateSweep = activeKeybox.copy(
      activeSpendingKeyset = destPrivateKeyset,
      keysets = listOf(destPrivateKeyset, sourcePrivateKeyset)
    )

    chaincodeDelegationTweakService.sweepPsbtWithTweaksResult =
      Ok(psbtMock.copy(base64 = tweakedPsbtBase64))

    wallets.getValue(destPrivateKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(sourcePrivateKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(destPrivateKeyset.localId).revealAddressResult =
      Ok(BitcoinAddress(destinationAddress))

    val result = sweepGenerator.generateSweep(keyboxWithPrivateSweep, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.first().psbt.base64.shouldBe(tweakedPsbtBase64)
    result.first().signaturePlan.shouldBe(SweepSignaturePlan.HardwareAndServer)
    result.first().sourceKeyset.shouldBe(sourcePrivateKeyset)

    wallets.getValue(sourcePrivateKeyset.localId).syncCalls.awaitItem()

    processorMock.processBatchCalls.awaitItem()
  }

  test("private destination sweep does not apply tweaks if using AppAndHardware signature plan") {
    // Source is legacy with same hw fingerprint as active keyset
    val sourceLegacyKeyset = lostAppKeyset1.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "keyset-legacy-source",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-legacy")),
        privateWalletRootXpub = null
      )
    )

    // Destination is private
    val destPrivateKeyset = activeKeyset.copy(
      f8eSpendingKeyset = activeKeyset.f8eSpendingKeyset.copy(
        privateWalletRootXpub = "xpub-dest-private-root"
      )
    )

    val keyboxWithMigrationSweep = activeKeybox.copy(
      activeSpendingKeyset = destPrivateKeyset,
      keysets = listOf(destPrivateKeyset, sourceLegacyKeyset)
    )

    // Setup app private key for source keyset
    appPrivateKeyDao.appSpendingKeys[sourceLegacyKeyset.appKey] = AppSpendingPrivateKey(
      ExtendedPrivateKey(sourceLegacyKeyset.appKey.key.xpub, "mnemonic")
    )

    wallets.getValue(destPrivateKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(sourceLegacyKeyset.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(keyboxWithMigrationSweep, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.first().psbt.base64.shouldBe(psbtMock.base64)
    result.first().signaturePlan.shouldBe(SweepSignaturePlan.AppAndHardware)

    wallets.getValue(sourceLegacyKeyset.localId).syncCalls.awaitItem()
    processorMock.processBatchCalls.awaitItem()
  }

  test("legacy-to-private inactive sweep applies migration tweaks correctly") {
    val tweakedPsbtBase64 = "migration-tweaked-psbt-base64"

    // Source is legacy with same hw fingerprint as active keyset
    val sourceLegacyKeyset = lostAppKeyset1.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "keyset-legacy-source",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-legacy")),
        privateWalletRootXpub = null
      )
    )

    // Destination is private
    val destPrivateKeyset = activeKeyset.copy(
      f8eSpendingKeyset = activeKeyset.f8eSpendingKeyset.copy(
        privateWalletRootXpub = "xpub-dest-private-root"
      )
    )

    val keyboxWithMigrationSweep = activeKeybox.copy(
      activeSpendingKeyset = destPrivateKeyset,
      keysets = listOf(destPrivateKeyset, sourceLegacyKeyset)
    )

    chaincodeDelegationTweakService.migrationSweepPsbtWithTweaksResult =
      Ok(psbtMock.copy(base64 = tweakedPsbtBase64))

    wallets.getValue(destPrivateKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(sourceLegacyKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(destPrivateKeyset.localId).revealAddressResult =
      Ok(BitcoinAddress(destinationAddress))

    val result = sweepGenerator.generateSweep(keyboxWithMigrationSweep, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.first().psbt.base64.shouldBe(tweakedPsbtBase64)
    result.first().signaturePlan.shouldBe(SweepSignaturePlan.HardwareAndServer)

    wallets.getValue(sourceLegacyKeyset.localId).syncCalls.awaitItem()
    processorMock.processBatchCalls.awaitItem()
  }

  test("sweep to private destination fails when tweak computation fails") {
    val destPrivateKeyset = activeKeyset.copy(
      f8eSpendingKeyset = activeKeyset.f8eSpendingKeyset.copy(
        privateWalletRootXpub = "xpub-dest-private-root"
      )
    )

    val keyboxWithTweakFailure = activeKeybox.copy(
      activeSpendingKeyset = destPrivateKeyset,
      keysets = listOf(destPrivateKeyset, lostHwKeyset1)
    )

    chaincodeDelegationTweakService.migrationSweepPsbtWithTweaksResult =
      Err(
        ChaincodeDelegationError.TweakComputation(
          cause = Exception("Tweak computation failed"),
          message = "Failed to compute tweaks"
        )
      )

    wallets.getValue(destPrivateKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(destPrivateKeyset.localId).revealAddressResult =
      Ok(BitcoinAddress(destinationAddress))

    val result = sweepGenerator.generateSweep(keyboxWithTweakFailure, sweepContext = SweepContext.InactiveWallet)

    result.shouldBeErrOfType<SweepGeneratorError.FailedToTweakPsbt>()

    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
    processorMock.processBatchCalls.awaitItem()
  }

  test("migration with multiple old keysets sweeps from all") {
    val oldMultisigKeyset1 = lostAppKeyset1.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "old-multisig-server-1",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-old-1")),
        privateWalletRootXpub = null
      )
    )

    val oldMultisigKeyset2 = lostAppKeyset2.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "old-multisig-server-2",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-old-2")),
        privateWalletRootXpub = null
      )
    )

    val privateActiveKeyset = activeKeyset.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "private-active-server",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-private")),
        privateWalletRootXpub = "xpub-private"
      )
    )

    val keyboxWithMultipleOld = activeKeybox.copy(
      activeSpendingKeyset = privateActiveKeyset,
      keysets = listOf(privateActiveKeyset, oldMultisigKeyset1, oldMultisigKeyset2)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset2.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(keyboxWithMultipleOld, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(2)
    result.map { it.sourceKeyset.f8eSpendingKeyset.keysetId }
      .shouldContainExactlyInAnyOrder("old-multisig-server-1", "old-multisig-server-2")
    // Assert that no tweaks are applied during PrivateWalletMigration
    result.forEach { it.psbt.base64 shouldBe "migration-tweaked-psbt" }

    // Consume turbine calls (2 addresses to watch + 4 sync calls)
    processorMock.processBatchCalls.awaitItem()
    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
    wallets.getValue(lostAppKeyset2.localId).syncCalls.awaitItem()
  }

  test("post-migration sweep detected and missing hw uses AppAndServer") {
    // Use a keyset where hardware is from a different device (different fingerprint)
    // to simulate lost hardware scenario
    val oldMultisigKeyset = lostHwKeyset1.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "old-multisig-server",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-old")),
        privateWalletRootXpub = null // Legacy keyset
      )
    )

    val privateActiveKeyset = activeKeyset.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "private-active-server",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-private")),
        privateWalletRootXpub = "xpub-private" // Private keyset
      )
    )

    val keyboxAfterMigration = activeKeybox.copy(
      activeSpendingKeyset = privateActiveKeyset,
      keysets = listOf(privateActiveKeyset, oldMultisigKeyset)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(keyboxAfterMigration, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.first().signaturePlan shouldBe SweepSignaturePlan.AppAndServer
    result.first().sourceKeyset.f8eSpendingKeyset.keysetId shouldBe "old-multisig-server"

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("post-migration sweep detected and missing app uses HardwareAndServer") {
    // Use a keyset without app key in dao to simulate lost app scenario
    val oldMultisigKeyset = lostAppKeyset1.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "old-multisig-server",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-old")),
        privateWalletRootXpub = null // Legacy keyset
      )
    )

    val privateActiveKeyset = activeKeyset.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "private-active-server",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-private")),
        privateWalletRootXpub = "xpub-private" // Private keyset
      )
    )

    val keyboxAfterMigration = activeKeybox.copy(
      activeSpendingKeyset = privateActiveKeyset,
      keysets = listOf(privateActiveKeyset, oldMultisigKeyset)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(keyboxAfterMigration, sweepContext = SweepContext.InactiveWallet).shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.first().signaturePlan shouldBe SweepSignaturePlan.HardwareAndServer
    result.first().sourceKeyset.f8eSpendingKeyset.keysetId shouldBe "old-multisig-server"

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
  }

  test("private wallet without local keysets returns error") {
    val privateActiveKeyset = activeKeyset.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "private-active-server",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-private")),
        privateWalletRootXpub = "xpub-private"
      )
    )

    val privateKeyboxWithoutLocal = activeKeybox.copy(
      activeSpendingKeyset = privateActiveKeyset,
      keysets = listOf(privateActiveKeyset),
      canUseKeyboxKeysets = false // This is the invalid state
    )

    val result = sweepGenerator.generateSweep(privateKeyboxWithoutLocal, sweepContext = SweepContext.InactiveWallet)

    result.shouldBeErr(SweepGeneratorError.PrivateWalletMissingLocalKeysets)
  }

  test("checks for descriptor backup before address generation") {
    descriptorBackupService.checkBackupForPrivateKeysetResult = Err(IllegalStateException("Backup not found"))

    val keybox = activeKeybox.copy(
      activeSpendingKeyset = PrivateSpendingKeysetMock,
      keysets = listOf(PrivateSpendingKeysetMock, lostHwKeyset1)
    )
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(keybox, sweepContext = SweepContext.InactiveWallet)
    result.shouldBeErrOfType<SweepGeneratorError.FailedToGenerateDestinationAddress>()

    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("estimates peek at the destination address instead of revealing one") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    val peekedAddress = BitcoinAddress("bc1qpeeked")
    wallets.getValue(activeKeyset.localId).peekAddressResult = Ok(peekedAddress)
    // Fails the estimate if the destination wallet is asked to reveal an address.
    wallets.getValue(activeKeyset.localId).newAddressResult = Err(Generic(Exception("revealed"), null))
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    sweepGenerator.generateSweep(
      keyboxWithLostAppKeyset,
      SweepContext.InactiveWallet,
      SweepGenerationContext.Estimate()
    ).shouldBeOkOfType<List<SweepPsbt>>()
      .single().destinationAddress.shouldBe(peekedAddress.address)

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
  }

  test("an estimate including the active keyset syncs its spending wallet rather than full scanning") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    sweepGenerator.generateSweep(
      keyboxWithLostAppKeyset,
      SweepContext.InactiveWallet,
      SweepGenerationContext.Estimate(includeActiveKeyset = true)
    ).shouldBeOkOfType<List<SweepPsbt>>()
      .map { it.sourceKeyset }
      .shouldContainExactly(lostAppKeyset1, activeKeyset)

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
    // Read through AppSpendingWalletProvider, so an ordinary sync of the wallet already in use.
    wallets.getValue(activeKeyset.localId).syncCalls.awaitItem().shouldBe(Unit)
  }

  test("an estimate without includeActiveKeyset leaves the active keyset out") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(keysets = listOf(activeKeyset, lostAppKeyset1))
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)

    sweepGenerator.generateSweep(
      keyboxWithLostAppKeyset,
      SweepContext.InactiveWallet,
      SweepGenerationContext.Estimate()
    ).shouldBeOkOfType<List<SweepPsbt>>()
      .map { it.sourceKeyset }
      .shouldContainExactly(lostAppKeyset1)

    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
  }

  test("skips address upload when context is Estimate") {
    val keyboxWithLostAppKeyset = activeKeybox.copy(
      keysets = listOf(activeKeyset, lostAppKeyset1, lostAppKeyset2)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset1.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostAppKeyset2.localId).createPsbtResult = Ok(psbtMock)

    // Generate sweep with Estimate context
    val result = sweepGenerator.generateSweep(
      keyboxWithLostAppKeyset,
      SweepContext.InactiveWallet,
      SweepGenerationContext.Estimate()
    ).shouldBeOkOfType<List<SweepPsbt>>()

    // Should still generate PSBTs successfully
    result.shouldHaveSize(2)
    result.shouldBe(
      listOf(
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.HardwareAndServer,
          lostAppKeyset1,
          destinationAddress
        ),
        SweepPsbt(
          psbtMock,
          SweepSignaturePlan.HardwareAndServer,
          lostAppKeyset2,
          destinationAddress
        )
      )
    )

    // Verify no address registration calls were made
    processorMock.processBatchCalls.expectNoEvents()

    // Verify wallets were still synced
    wallets.getValue(lostAppKeyset1.localId).syncCalls.awaitItem()
    wallets.getValue(lostAppKeyset2.localId).syncCalls.awaitItem()
  }

  test("W3 upgrade sweep uses AppAndHardware for old keysets with matching replaced fingerprint") {
    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(
      keyboxWithOldW1,
      sweepContext = SweepContext.W3Upgrade(replacedHardwareFingerprint = "cafebabe")
    ).shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.first().signaturePlan shouldBe SweepSignaturePlan.AppAndHardware
    result.first().sourceKeyset.f8eSpendingKeyset.keysetId shouldBe "old-w1-keyset-server"

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("W3 upgrade only applies AppAndHardware to keysets matching replaced fingerprint") {
    // Simulate W3 upgrade with multiple old keysets from different hardware devices.
    // Only the keyset matching the replaced W1 fingerprint ("cafebabe") should use
    // AppAndHardware. A keyset from an even older device ("baadf00d") should use AppAndServer.
    // Keyset from a different, even older hardware device — reuse lostBothKeyset's localId
    // so the existing wallet mock is available
    val olderHwKeyset = lostBothKeyset.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "older-hw-keyset-server",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-older")),
        privateWalletRootXpub = null
      ),
      hardwareKey = HwSpendingPublicKey(
        DescriptorPublicKeyMock("hw-dpub-older", fingerprint = "baadf00d")
      )
    )
    // Add app key for older keyset so it's app-signable
    appPrivateKeyDao.appSpendingKeys[olderHwKeyset.appKey] = AppSpendingPrivateKey(
      ExtendedPrivateKey(olderHwKeyset.appKey.key.xpub, "mnemonic")
    )

    val keyboxWithMultipleOldHw = activeKeybox.copy(
      keysets = listOf(activeKeyset, oldW1Keyset, olderHwKeyset)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostBothKeyset.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(
      keyboxWithMultipleOldHw,
      sweepContext = SweepContext.W3Upgrade(replacedHardwareFingerprint = "cafebabe")
    ).shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(2)
    // W1 keyset matches replaced fingerprint → AppAndHardware
    val w1Sweep = result.first { it.sourceKeyset.f8eSpendingKeyset.keysetId == "old-w1-keyset-server" }
    w1Sweep.signaturePlan shouldBe SweepSignaturePlan.AppAndHardware
    // Older keyset does NOT match replaced fingerprint → AppAndServer
    val olderSweep = result.first {
      it.sourceKeyset.f8eSpendingKeyset.keysetId == "older-hw-keyset-server"
    }
    olderSweep.signaturePlan shouldBe SweepSignaturePlan.AppAndServer

    processorMock.processBatchCalls.awaitItem()
    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
    wallets.getValue(lostBothKeyset.localId).syncCalls.awaitItem()
  }

  test("without W3Upgrade context, fingerprint mismatch still uses AppAndServer") {
    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(keyboxWithOldW1, sweepContext = SweepContext.InactiveWallet)
      .shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.first().signaturePlan shouldBe SweepSignaturePlan.AppAndServer
    result.first().sourceKeyset.f8eSpendingKeyset.keysetId shouldBe "old-w1-keyset-server"

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("inactive hardware sweep only includes keysets matching supplied hardware fingerprint") {
    val unrelatedHwKeyset = lostBothKeyset.copy(
      f8eSpendingKeyset = F8eSpendingKeyset(
        keysetId = "unrelated-hw-keyset-server",
        spendingPublicKey = F8eSpendingPublicKey(DescriptorPublicKeyMock("server-dpub-unrelated")),
        privateWalletRootXpub = null
      ),
      hardwareKey = HwSpendingPublicKey(
        DescriptorPublicKeyMock("hw-dpub-unrelated", fingerprint = "baadf00d")
      )
    )
    appPrivateKeyDao.appSpendingKeys[unrelatedHwKeyset.appKey] = AppSpendingPrivateKey(
      ExtendedPrivateKey(unrelatedHwKeyset.appKey.key.xpub, "mnemonic")
    )
    val keybox = activeKeybox.copy(
      keysets = listOf(activeKeyset, oldW1Keyset, unrelatedHwKeyset)
    )

    wallets.getValue(activeKeyset.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)
    wallets.getValue(lostBothKeyset.localId).createPsbtResult = Ok(psbtMock)

    val result = sweepGenerator.generateSweep(
      keybox,
      sweepContext = SweepContext.InactiveHardware(hardwareFingerprint = "cafebabe")
    ).shouldBeOkOfType<List<SweepPsbt>>()

    result.shouldHaveSize(1)
    result.single().sourceKeyset.f8eSpendingKeyset.keysetId.shouldBe("old-w1-keyset-server")
    result.single().signaturePlan.shouldBe(SweepSignaturePlan.AppAndHardware)

    processorMock.processBatchCalls.awaitItem()
    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }

  test("skips descriptor backup check when context is Estimate for private wallet") {
    // Set descriptor backup check to fail - this should NOT be reached during Estimate
    descriptorBackupService.checkBackupForPrivateKeysetResult = Err(IllegalStateException("Backup not found"))

    val keybox = activeKeybox.copy(
      activeSpendingKeyset = PrivateSpendingKeysetMock,
      keysets = listOf(PrivateSpendingKeysetMock, lostHwKeyset1)
    )
    wallets.getValue(lostHwKeyset1.localId).createPsbtResult = Ok(psbtMock)

    // With Estimate context, the descriptor backup check should be skipped
    val result = sweepGenerator.generateSweep(keybox, SweepContext.InactiveWallet, SweepGenerationContext.Estimate())
    result.shouldBeOkOfType<List<SweepPsbt>>()

    wallets.getValue(lostHwKeyset1.localId).syncCalls.awaitItem()
  }
})
