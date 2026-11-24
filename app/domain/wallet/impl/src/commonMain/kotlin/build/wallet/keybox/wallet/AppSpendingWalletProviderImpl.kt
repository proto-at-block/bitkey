package build.wallet.keybox.wallet

import build.wallet.bitcoin.AppPrivateKeyDao
import build.wallet.bitcoin.descriptor.BitcoinMultiSigDescriptorBuilder
import build.wallet.bitcoin.descriptor.FrostWalletDescriptorFactory
import build.wallet.bitcoin.wallet.Bdk2InitialSyncCompletionDao
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitcoin.wallet.SpendingWalletDescriptor
import build.wallet.bitcoin.wallet.SpendingWalletProvider
import build.wallet.bitcoin.wallet.SpendingWalletV2Provider
import build.wallet.bitkey.app.AppSpendingPrivateKey
import build.wallet.bitkey.app.AppSpendingPublicKey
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
import com.github.michaelbull.result.toErrorIfNull
import kotlinx.coroutines.flow.first

@BitkeyInject(AppScope::class)
class AppSpendingWalletProviderImpl(
  private val spendingWalletProvider: SpendingWalletProvider,
  private val spendingWalletV2Provider: SpendingWalletV2Provider,
  private val bdk2FeatureFlag: Bdk2FeatureFlag,
  private val featureFlagService: FeatureFlagService,
  private val appPrivateKeyDao: AppPrivateKeyDao,
  private val descriptorBuilder: BitcoinMultiSigDescriptorBuilder,
  private val frostWalletDescriptorFactory: FrostWalletDescriptorFactory,
  private val bdk2InitialSyncCompletionDao: Bdk2InitialSyncCompletionDao,
) : AppSpendingWalletProvider {
  override suspend fun getSpendingWallet(
    keyset: SpendingKeyset,
  ): Result<SpendingWallet, Throwable> =
    coroutineBinding {
      val walletDescriptor =
        walletDescriptor(keyset)
          .logFailure { "Error creating wallet descriptor for keyset." }
          .bind()

      if (isBdk2Enabled()) {
        spendingWalletV2Provider
          .getWallet(walletDescriptor)
          .logFailure { "Error creating v2 wallet for keyset." }
          .bind()
      } else {
        invalidateBdk2InitialSyncs()
        spendingWalletProvider
          .getWallet(walletDescriptor)
          .logFailure { "Error creating wallet for keyset." }
          .bind()
      }
    }

  override suspend fun getSpendingWallet(
    keybox: SoftwareKeybox,
  ): Result<SpendingWallet, Throwable> =
    coroutineBinding {
      val walletDescriptor =
        walletDescriptor(keybox)
          .logFailure { "Error creating wallet descriptor for keybox." }
          .bind()

      if (isBdk2Enabled()) {
        spendingWalletV2Provider
          .getWallet(walletDescriptor)
          .logFailure { "Error creating v2 wallet for keybox." }
          .bind()
      } else {
        invalidateBdk2InitialSyncs()
        spendingWalletProvider
          .getWallet(walletDescriptor)
          .logFailure { "Error creating wallet for keybox." }
          .bind()
      }
    }

  /**
   * Whether BDK2 is enabled for this launch. The flag reads its default, off, until feature flags
   * load at launch, and acting on that would clear every wallet's BDK2 initial sync marker. So this
   * waits for them to load, like the app does before showing anything.
   */
  private suspend fun isBdk2Enabled(): Boolean {
    featureFlagService.flagsInitialized.first { it }
    return bdk2FeatureFlag.isEnabled()
  }

  /**
   * Legacy BDK is about to track this account's activity, which every BDK2 database will miss.
   * Clear the BDK2 completion markers so that, if BDK2 is enabled again, each BDK2 wallet full
   * scans instead of trusting its stale database.
   */
  private suspend fun invalidateBdk2InitialSyncs() {
    bdk2InitialSyncCompletionDao.invalidateAll()
      .logFailure { "Error invalidating BDK2 initial sync markers." }
  }

  private suspend fun walletDescriptor(
    keyset: SpendingKeyset,
  ): Result<SpendingWalletDescriptor, Throwable> =
    coroutineBinding {
      val appPrivateSpendingKey = readAppPrivateSpendingKey(keyset.appKey).bind()
      val receivingDescriptor =
        descriptorBuilder.spendingReceivingDescriptor(
          appPrivateKey = appPrivateSpendingKey.key,
          hardwareKey = keyset.hardwareKey.key,
          serverKey = keyset.f8eSpendingKeyset.spendingPublicKey.key
        )
      val changeDescriptor =
        descriptorBuilder.spendingChangeDescriptor(
          appPrivateKey = appPrivateSpendingKey.key,
          hardwareKey = keyset.hardwareKey.key,
          serverKey = keyset.f8eSpendingKeyset.spendingPublicKey.key
        )
      SpendingWalletDescriptor(
        identifier = keyset.localId,
        networkType = keyset.networkType,
        receivingDescriptor = receivingDescriptor,
        changeDescriptor = changeDescriptor
      )
    }

  private suspend fun walletDescriptor(
    keybox: SoftwareKeybox,
  ): Result<SpendingWalletDescriptor, Throwable> =
    coroutineBinding {
      frostWalletDescriptorFactory.spendingWalletDescriptor(
        softwareKeybox = keybox
      )
    }

  private suspend fun readAppPrivateSpendingKey(
    publicKey: AppSpendingPublicKey,
  ): Result<AppSpendingPrivateKey, Throwable> {
    return appPrivateKeyDao.getAppSpendingPrivateKey(publicKey)
      .toErrorIfNull { IllegalStateException("App spending private key not found") }
  }
}
