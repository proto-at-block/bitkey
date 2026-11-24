package build.wallet.keybox.wallet

import build.wallet.bitcoin.AppPrivateKeyDaoFake
import build.wallet.bitcoin.descriptor.BitcoinMultiSigDescriptorBuilderMock
import build.wallet.bitcoin.descriptor.FrostWalletDescriptorFactoryFake
import build.wallet.bitcoin.wallet.Bdk2InitialSyncCompletionDaoImpl
import build.wallet.bitcoin.wallet.SpendingWalletFake
import build.wallet.bitcoin.wallet.SpendingWalletProviderMock
import build.wallet.bitcoin.wallet.SpendingWalletV2ProviderMock
import build.wallet.bitkey.app.AppSpendingKeypair
import build.wallet.bitkey.spending.AppSpendingPrivateKeyMock
import build.wallet.bitkey.spending.SpendingKeysetMock
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagServiceFake
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.feature.flags.setBdk2Enabled
import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

class AppSpendingWalletProviderImplTests : FunSpec({

  val spendingWalletProvider = SpendingWalletProviderMock()
  val spendingWalletV2Provider = SpendingWalletV2ProviderMock()
  val featureFlagDao = FeatureFlagDaoFake()
  val bdk2FeatureFlag = Bdk2FeatureFlag(featureFlagDao)
  val featureFlagService = FeatureFlagServiceFake()
  val appPrivateKeyDao = AppPrivateKeyDaoFake()
  val descriptorBuilder = BitcoinMultiSigDescriptorBuilderMock()
  val frostWalletDescriptorFactory = FrostWalletDescriptorFactoryFake()
  val keyValueStoreFactory = KeyValueStoreFactoryFake()
  val bdk2InitialSyncCompletionDao = Bdk2InitialSyncCompletionDaoImpl(keyValueStoreFactory)

  val v1Wallet = SpendingWalletFake(identifier = "v1-wallet")
  val v2Wallet = SpendingWalletFake(identifier = "v2-wallet")

  val provider = AppSpendingWalletProviderImpl(
    spendingWalletProvider = spendingWalletProvider,
    spendingWalletV2Provider = spendingWalletV2Provider,
    bdk2FeatureFlag = bdk2FeatureFlag,
    featureFlagService = featureFlagService,
    appPrivateKeyDao = appPrivateKeyDao,
    descriptorBuilder = descriptorBuilder,
    frostWalletDescriptorFactory = frostWalletDescriptorFactory,
    bdk2InitialSyncCompletionDao = bdk2InitialSyncCompletionDao
  )

  beforeTest {
    featureFlagDao.reset()
    bdk2FeatureFlag.reset()
    bdk2FeatureFlag.initializeFromDao()
    featureFlagService.flagsInitialized.value = true
    appPrivateKeyDao.reset()
    spendingWalletV2Provider.reset()
    keyValueStoreFactory.clear()
    spendingWalletProvider.walletResult = Ok(v1Wallet)
    spendingWalletV2Provider.walletResult = Ok(v2Wallet)

    // Set up the app private key for the keyset
    appPrivateKeyDao.storeAppSpendingKeyPair(
      AppSpendingKeypair(
        publicKey = SpendingKeysetMock.appKey,
        privateKey = AppSpendingPrivateKeyMock
      )
    )
  }

  test("uses legacy wallet provider when feature flag is disabled") {
    bdk2FeatureFlag.setBdk2Enabled(false)

    val result = provider.getSpendingWallet(SpendingKeysetMock)

    result.shouldBeOk()
    result.value.identifier.shouldBe("v1-wallet")
  }

  test("uses V2 wallet provider when feature flag is enabled") {
    bdk2FeatureFlag.setBdk2Enabled(true)

    val result = provider.getSpendingWallet(SpendingKeysetMock)

    result.shouldBeOk()
    result.value.identifier.shouldBe("v2-wallet")
  }

  test("legacy wallet provider invalidates every BDK2 initial sync marker") {
    bdk2InitialSyncCompletionDao.markComplete("active-keyset").shouldBeOk()
    bdk2InitialSyncCompletionDao.markComplete("inactive-keyset").shouldBeOk()
    bdk2FeatureFlag.setBdk2Enabled(false)

    provider.getSpendingWallet(SpendingKeysetMock).shouldBeOk()

    bdk2InitialSyncCompletionDao.isComplete("active-keyset").shouldBeOk(false)
    bdk2InitialSyncCompletionDao.isComplete("inactive-keyset").shouldBeOk(false)
  }

  test("waits for feature flags to load before picking a wallet or clearing BDK2 markers") {
    bdk2InitialSyncCompletionDao.markComplete(SpendingKeysetMock.localId).shouldBeOk()
    // Until flags load at launch, the flag reads its default even if BDK2 is enabled.
    featureFlagService.flagsInitialized.value = false
    bdk2FeatureFlag.setBdk2Enabled(false)

    coroutineScope {
      val wallet = async(start = CoroutineStart.UNDISPATCHED) {
        provider.getSpendingWallet(SpendingKeysetMock)
      }
      wallet.isCompleted.shouldBeFalse()
      bdk2InitialSyncCompletionDao.isComplete(SpendingKeysetMock.localId).shouldBeOk(true)

      bdk2FeatureFlag.setBdk2Enabled(true)
      featureFlagService.flagsInitialized.value = true

      wallet.await().shouldBeOk().identifier.shouldBe("v2-wallet")
    }
    bdk2InitialSyncCompletionDao.isComplete(SpendingKeysetMock.localId).shouldBeOk(true)
  }

  test("V2 wallet provider keeps BDK2 initial sync markers") {
    bdk2InitialSyncCompletionDao.markComplete("active-keyset").shouldBeOk()
    bdk2FeatureFlag.setBdk2Enabled(true)

    provider.getSpendingWallet(SpendingKeysetMock).shouldBeOk()

    bdk2InitialSyncCompletionDao.isComplete("active-keyset").shouldBeOk(true)
  }
})
