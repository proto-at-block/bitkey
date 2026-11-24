package build.wallet.bitcoin.wallet

import bitkey.account.AccountConfigService
import build.wallet.bitcoin.bdk.BdkTransactionMapperV2
import build.wallet.bitcoin.bdk.BdkWalletProvider
import build.wallet.bitcoin.bdk.BdkWalletSyncerV2
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimator
import build.wallet.bitcoin.metadata.FrozenOutPointsReader
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.platform.app.AppSessionManager
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.map
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@BitkeyInject(AppScope::class)
class SpendingWalletV2ProviderImpl(
  private val bdkWalletProvider: BdkWalletProvider,
  private val appSessionManager: AppSessionManager,
  private val accountConfigService: AccountConfigService,
  private val bdkTransactionMapperV2: BdkTransactionMapperV2,
  private val bdkWalletSyncerV2: BdkWalletSyncerV2,
  private val bdk2InitialSyncCompletionDao: Bdk2InitialSyncCompletionDao,
  private val bdk2ReservedChangeDao: Bdk2ReservedChangeDao,
  private val bitcoinFeeRateEstimator: BitcoinFeeRateEstimator,
  private val feeBumpVerifier: FeeBumpVerifier,
  private val speedUpVerificationFeatureFlag: SpeedUpVerificationFeatureFlag,
  private val frozenOutPointsReader: FrozenOutPointsReader,
) : SpendingWalletV2Provider {
  /**
   * One instance per wallet, like the BDK wallet underneath. Only the instance that ran a sync
   * publishes its results, so separate instances would each keep their own stale balance and
   * transactions. Several readers share some wallets, such as an old keyset's wallet, which both
   * activity and the sweep check scan.
   */
  private val wallets = mutableMapOf<String, SpendingWalletV2Impl>()
  private val walletsLock = Mutex()

  override suspend fun getWallet(
    walletDescriptor: WalletDescriptor,
  ): Result<SpendingWallet, Throwable> {
    val bitcoinNetwork = accountConfigService.activeOrDefaultConfig().value.bitcoinNetworkType
    if (bitcoinNetwork != walletDescriptor.networkType) {
      return Err(
        SpendingWalletV2Error.NetworkMismatch(
          walletNetwork = walletDescriptor.networkType.name,
          appNetwork = bitcoinNetwork.name
        )
      )
    }

    return walletsLock.withLock {
      wallets[walletDescriptor.identifier]?.let { return@withLock Ok(it) }

      bdkWalletProvider.getBdkWalletV2(walletDescriptor)
        .map { bdkWallet ->
          // The persister is read after the wallet, so a database recreated while opening the
          // wallet is the one this instance syncs into.
          SpendingWalletV2Impl(
            identifier = walletDescriptor.identifier,
            networkType = walletDescriptor.networkType,
            bdkWallet = bdkWallet,
            persister = bdkWalletProvider.getPersister(walletDescriptor.identifier),
            appSessionManager = appSessionManager,
            bdkTransactionMapperV2 = bdkTransactionMapperV2,
            bdkWalletSyncerV2 = bdkWalletSyncerV2,
            bdk2InitialSyncCompletionDao = bdk2InitialSyncCompletionDao,
            bdk2ReservedChangeDao = bdk2ReservedChangeDao,
            bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
            walletDescriptor = walletDescriptor,
            feeBumpVerifier = feeBumpVerifier,
            speedUpVerificationFeatureFlag = speedUpVerificationFeatureFlag,
            frozenOutPointsReader = frozenOutPointsReader
          )
        }
        .onSuccess { wallet -> wallets[walletDescriptor.identifier] = wallet }
    }
  }
}
