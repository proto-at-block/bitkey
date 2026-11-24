package build.wallet.bitcoin.wallet

import bitkey.account.AccountConfigServiceFake
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.bdk.BdkTransactionMapperV2
import build.wallet.bitcoin.bdk.BdkWalletProviderMock
import build.wallet.bitcoin.bdk.BdkWalletSyncerV2Fake
import build.wallet.bitcoin.descriptor.BitcoinDescriptor.Spending
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.testing.shouldBeOk
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import uniffi.bdk.NoPointer
import uniffi.bdk.Persister
import uniffi.bdk.Wallet as BdkV2Wallet

class SpendingWalletV2ProviderImplTests : FunSpec({
  val accountConfigService = AccountConfigServiceFake()
  val appSessionManager = AppSessionManagerFake()
  val bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock()
  val bdk2InitialSyncCompletionDao =
    Bdk2InitialSyncCompletionDaoImpl(KeyValueStoreFactoryFake())

  val bdkWalletProvider =
    BdkWalletProviderMock(
      walletV2 = BdkV2Wallet(NoPointer),
      persister = Persister(NoPointer)
    )

  val mapper =
    object : BdkTransactionMapperV2 {
      override suspend fun createTransaction(
        txDetails: uniffi.bdk.TxDetails,
        wallet: BdkV2Wallet,
        networkType: BitcoinNetworkType,
      ) = error("Not used in these tests")

      override fun createUtxo(
        localOutput: uniffi.bdk.LocalOutput,
        isCoinbase: Boolean,
      ) = error("Not used in these tests")
    }
  val walletSyncer = BdkWalletSyncerV2Fake(turbines::create)

  lateinit var provider: SpendingWalletV2ProviderImpl

  beforeTest {
    accountConfigService.reset()
    walletSyncer.reset()
    provider =
      SpendingWalletV2ProviderImpl(
        bdkWalletProvider = bdkWalletProvider,
        appSessionManager = appSessionManager,
        accountConfigService = accountConfigService,
        bdkTransactionMapperV2 = mapper,
        bdkWalletSyncerV2 = walletSyncer,
        bdk2InitialSyncCompletionDao = bdk2InitialSyncCompletionDao,
        bdk2ReservedChangeDao = Bdk2ReservedChangeDaoImpl(KeyValueStoreFactoryFake()),
        bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
        feeBumpVerifier = FeeBumpVerifierFake(),
        speedUpVerificationFeatureFlag = SpeedUpVerificationFeatureFlag(FeatureFlagDaoFake()),
        frozenOutPointsReader = FrozenOutPointsReaderFake()
      )
  }

  test("creates SpendingWalletV2Impl when networks match") {
    accountConfigService.setBitcoinNetworkType(BitcoinNetworkType.SIGNET)

    val descriptor =
      SpendingWalletDescriptor(
        identifier = "test-wallet",
        networkType = BitcoinNetworkType.SIGNET,
        receivingDescriptor = Spending("receiving"),
        changeDescriptor = Spending("change")
      )

    val wallet = provider.getWallet(descriptor).shouldBeOk()
    wallet.identifier.shouldBe(descriptor.identifier)
    wallet.networkType.shouldBe(descriptor.networkType)
    (wallet is SpendingWalletV2Impl).shouldBe(true)
  }

  test("returns one instance per wallet identifier") {
    accountConfigService.setBitcoinNetworkType(BitcoinNetworkType.SIGNET)
    val descriptor =
      SpendingWalletDescriptor(
        identifier = "test-wallet",
        networkType = BitcoinNetworkType.SIGNET,
        receivingDescriptor = Spending("receiving"),
        changeDescriptor = Spending("change")
      )

    // Readers sharing a wallet see each other's syncs only through the same instance.
    provider.getWallet(descriptor).shouldBeOk()
      .shouldBeSameInstanceAs(provider.getWallet(descriptor).shouldBeOk())
    provider.getWallet(descriptor.copy(identifier = "other-wallet")).shouldBeOk()
      .shouldNotBeSameInstanceAs(provider.getWallet(descriptor).shouldBeOk())
  }
})
