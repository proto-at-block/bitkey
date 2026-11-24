package build.wallet.pricechart

import build.wallet.analytics.events.EventTracker
import build.wallet.analytics.v1.Action
import build.wallet.database.BitkeyDatabaseProvider
import build.wallet.db.DbError
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logFailure
import build.wallet.sqldelight.asFlowOfOneOrNull
import build.wallet.sqldelight.awaitAsOneOrNullResult
import build.wallet.sqldelight.awaitTransaction
import build.wallet.sqldelight.awaitTransactionWithResult
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.map
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private const val PREF_DEFAULT = true

@BitkeyInject(AppScope::class)
class BitcoinPriceCardPreferenceImpl(
  private val databaseProvider: BitkeyDatabaseProvider,
  private val eventTracker: EventTracker,
  appCoroutineScope: CoroutineScope,
) : BitcoinPriceCardPreference {
  override val isEnabled: StateFlow<Boolean> =
    flow {
      databaseProvider.database()
        .bitcoinPriceCardPreferenceQueries
        .getBitcoinPriceCardPreference()
        .asFlowOfOneOrNull()
        .map { it.get()?.enabled ?: PREF_DEFAULT }
        .collect(::emit)
    }
      .stateIn(appCoroutineScope, SharingStarted.Eagerly, PREF_DEFAULT)

  override suspend fun get(): Result<Boolean, DbError> {
    return databaseProvider.database()
      .bitcoinPriceCardPreferenceQueries
      .getBitcoinPriceCardPreference()
      .awaitAsOneOrNullResult()
      .logFailure { "Unable to get bitcoin price card entity" }
      .map { (it?.enabled ?: PREF_DEFAULT) }
  }

  override suspend fun set(enabled: Boolean): Result<Unit, DbError> {
    return databaseProvider.database()
      .bitcoinPriceCardPreferenceQueries
      .awaitTransaction {
        setBitcoinPriceCardPreference(enabled)
      }.onSuccess {
        if (enabled) {
          eventTracker.track(Action.ACTION_APP_BITCOIN_PRICE_CARD_ENABLED)
        } else {
          eventTracker.track(Action.ACTION_APP_BITCOIN_PRICE_CARD_DISABLED)
        }
      }
  }

  override suspend fun clear(): Result<Unit, DbError> {
    return databaseProvider.database()
      .bitcoinPriceCardPreferenceQueries
      .awaitTransactionWithResult {
        clear()
      }
  }
}
