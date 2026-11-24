package build.wallet.keybox.wallet

import build.wallet.bitcoin.descriptor.FrostWalletDescriptorFactory
import build.wallet.bitcoin.wallet.SpendingWalletV2Provider
import build.wallet.bitcoin.wallet.WatchingWallet
import build.wallet.bitcoin.wallet.WatchingWalletProvider
import build.wallet.bitcoin.wallet.watchingWalletIdentifier
import build.wallet.bitkey.keybox.SoftwareKeybox
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.FeatureFlagService
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.logging.logFailure
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import kotlinx.coroutines.flow.first

@BitkeyInject(AppScope::class)
class KeysetWalletProviderImpl(
  private val watchingWalletProvider: WatchingWalletProvider,
  private val spendingWalletV2Provider: SpendingWalletV2Provider,
  private val watchingWalletDescriptorProvider: WatchingWalletDescriptorProvider,
  private val frostWalletDescriptorFactory: FrostWalletDescriptorFactory,
  private val bdk2FeatureFlag: Bdk2FeatureFlag,
  private val featureFlagService: FeatureFlagService,
) : KeysetWalletProvider {
  override suspend fun getWatchingWallet(
    keyset: SpendingKeyset,
  ): Result<WatchingWallet, Throwable> =
    coroutineBinding {
      val walletDescriptor =
        watchingWalletDescriptorProvider.walletDescriptor(keyset)
          .logFailure { "Error creating watching wallet descriptor for keyset." }
          .bind()

      if (isBdk2Enabled()) {
        // The BDK2 database for keyset.localId belongs to that keyset's spending wallet. Use the
        // watch-only wallet the rest of the app keeps for inactive keysets instead, so every
        // reader shares one sync state.
        spendingWalletV2Provider
          .getWallet(walletDescriptor.copy(identifier = keyset.watchingWalletIdentifier))
          .logFailure { "Error creating v2 watching wallet for keyset." }
          .bind()
      } else {
        // Legacy BDK asks for keyset.localId, the keyset's spending wallet database. A legacy sweep
        // takes its destination address from this wallet, so sharing that database usually keeps
        // it from reusing addresses the spending wallet already handed out. Not always: the legacy
        // provider caches wallets by descriptor, so if activity or export already opened this
        // keyset under its watching identifier, that wallet comes back instead.
        watchingWalletProvider
          .getWallet(walletDescriptor)
          .logFailure { "Error creating watching wallet for keyset." }
          .bind()
      }
    }

  override suspend fun getWatchingWallet(
    softwareKeybox: SoftwareKeybox,
  ): Result<WatchingWallet, Throwable> {
    // Same identifier and public descriptor as the software keybox's spending wallet, so this
    // opens that wallet's database on either BDK version.
    val walletDescriptor =
      frostWalletDescriptorFactory.watchingWalletDescriptor(softwareKeybox = softwareKeybox)
    return if (isBdk2Enabled()) {
      spendingWalletV2Provider.getWallet(walletDescriptor)
    } else {
      watchingWalletProvider.getWallet(walletDescriptor)
    }
  }

  /**
   * The flag reads its default, off, until feature flags load at launch, so wait for them like
   * [AppSpendingWalletProviderImpl] does.
   */
  private suspend fun isBdk2Enabled(): Boolean {
    featureFlagService.flagsInitialized.first { it }
    return bdk2FeatureFlag.isEnabled()
  }
}
