package build.wallet.bitcoin.metadata

import build.wallet.account.AccountService
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.logging.logFailure
import com.github.michaelbull.result.mapBoth
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@BitkeyInject(AppScope::class)
class CoinControlGateImpl(
  private val coinControlFeatureFlag: CoinControlFeatureFlag,
  private val coinControlPreference: CoinControlPreference,
  private val accountService: AccountService,
  private val walletMetadataDao: WalletMetadataDao,
) : CoinControlGate {
  override fun isOn(): Flow<Boolean> =
    coinControlFeatureFlag.flagValue()
      .map { flag -> flag.isEnabled() }
      .distinctUntilChanged()
      .flatMapLatest { flagOn ->
        when {
          !flagOn -> flowOf(false)
          else -> coinControlPreference.isEnabled().flatMapLatest { turnedOn ->
            // Locks are only read while the preference is off, which is the only time they count.
            if (turnedOn) flowOf(true) else hasLockedCoins()
          }
        }
      }
      .distinctUntilChanged()

  override suspend fun isOnNow(): Boolean = isOn().first()

  private fun hasLockedCoins(): Flow<Boolean> =
    accountService.activeAccount()
      .flatMapLatest { account ->
        when (account) {
          null -> flowOf(false)
          else ->
            walletMetadataDao
              .freezeStates(WalletMetadataAccountId.fromAccountId(account.accountId))
              .map { result ->
                result
                  .logFailure { "Could not read coin locks for coin control" }
                  .mapBoth(
                    success = { states -> states.frozenOutPoints().isNotEmpty() },
                    failure = { false }
                  )
              }
        }
      }
}
