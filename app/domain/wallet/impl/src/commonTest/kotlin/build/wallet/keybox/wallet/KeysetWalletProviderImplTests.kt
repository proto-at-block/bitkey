package build.wallet.keybox.wallet

import build.wallet.bitcoin.descriptor.BitcoinMultiSigDescriptorBuilderMock
import build.wallet.bitcoin.descriptor.FrostWalletDescriptorFactoryFake
import build.wallet.bitcoin.wallet.SpendingWalletFake
import build.wallet.bitcoin.wallet.SpendingWalletV2ProviderMock
import build.wallet.bitcoin.wallet.WatchingWalletProviderMock
import build.wallet.bitcoin.wallet.watchingWalletIdentifier
import build.wallet.bitkey.keybox.SoftwareKeyboxMock
import build.wallet.bitkey.spending.SpendingKeysetMock
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagServiceFake
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.feature.flags.setBdk2Enabled
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

class KeysetWalletProviderImplTests : FunSpec({

  val v1Wallet = SpendingWalletFake(identifier = "v1-wallet")
  val v2Wallet = SpendingWalletFake(identifier = "v2-wallet")
  val watchingWalletProvider = WatchingWalletProviderMock(v1Wallet)
  val spendingWalletV2Provider = SpendingWalletV2ProviderMock(Ok(v2Wallet))
  val featureFlagDao = FeatureFlagDaoFake()
  val bdk2FeatureFlag = Bdk2FeatureFlag(featureFlagDao)
  val featureFlagService = FeatureFlagServiceFake()

  val provider = KeysetWalletProviderImpl(
    watchingWalletProvider = watchingWalletProvider,
    spendingWalletV2Provider = spendingWalletV2Provider,
    watchingWalletDescriptorProvider =
      WatchingWalletDescriptorProviderImpl(BitcoinMultiSigDescriptorBuilderMock()),
    frostWalletDescriptorFactory = FrostWalletDescriptorFactoryFake(),
    bdk2FeatureFlag = bdk2FeatureFlag,
    featureFlagService = featureFlagService
  )

  beforeTest {
    featureFlagDao.reset()
    bdk2FeatureFlag.reset()
    bdk2FeatureFlag.initializeFromDao()
    featureFlagService.flagsInitialized.value = true
    watchingWalletProvider.reset()
    spendingWalletV2Provider.reset()
  }

  test("with BDK1, returns the BDK1 watching wallet for the keyset") {
    bdk2FeatureFlag.setBdk2Enabled(false)

    provider.getWatchingWallet(SpendingKeysetMock).shouldBeOk().shouldBe(v1Wallet)

    watchingWalletProvider.requestedDescriptors.value.map { it.identifier }
      .shouldContainExactly(SpendingKeysetMock.localId)
    spendingWalletV2Provider.requestedDescriptors.value.shouldBeEmpty()
  }

  test("with BDK2, returns the BDK2 inactive-keyset wallet, not the keyset's spending wallet") {
    bdk2FeatureFlag.setBdk2Enabled(true)

    provider.getWatchingWallet(SpendingKeysetMock).shouldBeOk().shouldBe(v2Wallet)

    spendingWalletV2Provider.requestedDescriptors.value.map { it.identifier }
      .shouldContainExactly(SpendingKeysetMock.watchingWalletIdentifier)
    watchingWalletProvider.requestedDescriptors.value.shouldBeEmpty()
  }

  test("with BDK2, returns the BDK2 wallet for a software keybox") {
    bdk2FeatureFlag.setBdk2Enabled(true)

    provider.getWatchingWallet(SoftwareKeyboxMock).shouldBeOk().shouldBe(v2Wallet)

    spendingWalletV2Provider.requestedDescriptors.value.map { it.identifier }
      .shouldContainExactly(SoftwareKeyboxMock.id)
  }

  test("waits for feature flags to load before picking a wallet") {
    // Until flags load at launch, the flag reads its default even if BDK2 is enabled.
    featureFlagService.flagsInitialized.value = false
    bdk2FeatureFlag.setBdk2Enabled(false)

    coroutineScope {
      val wallet = async(start = CoroutineStart.UNDISPATCHED) {
        provider.getWatchingWallet(SpendingKeysetMock)
      }
      wallet.isCompleted.shouldBeFalse()

      bdk2FeatureFlag.setBdk2Enabled(true)
      featureFlagService.flagsInitialized.value = true

      wallet.await().shouldBeOk().shouldBe(v2Wallet)
    }
  }
})
