package build.wallet.pricechart

import build.wallet.database.BitkeyDatabaseProvider
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.sqldelight.asFlowOfOneOrNull
import build.wallet.sqldelight.awaitTransaction
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

private const val PREF_DEFAULT = true

@BitkeyInject(AppScope::class)
class HomeActionVisibilityPreferenceImpl(
  private val databaseProvider: BitkeyDatabaseProvider,
  appCoroutineScope: CoroutineScope,
) : HomeActionVisibilityPreference {
  private val preference = flow {
    databaseProvider.database()
      .homeActionVisibilityPreferenceQueries
      .getHomeActionVisibilityPreference()
      .asFlowOfOneOrNull()
      .map { it.get() }
      .collect(::emit)
  }.stateIn(appCoroutineScope, SharingStarted.Eagerly, null)

  override val isBuyVisible: StateFlow<Boolean> = preference
    .map { it?.buyVisible ?: PREF_DEFAULT }
    .stateIn(appCoroutineScope, SharingStarted.Eagerly, PREF_DEFAULT)

  override val isSellVisible: StateFlow<Boolean> = preference
    .map { it?.sellVisible ?: PREF_DEFAULT }
    .stateIn(appCoroutineScope, SharingStarted.Eagerly, PREF_DEFAULT)

  override suspend fun setBuyVisible(visible: Boolean): Result<Unit, Error> =
    databaseProvider.database()
      .homeActionVisibilityPreferenceQueries
      .awaitTransaction {
        setBuyVisible(visible)
      }

  override suspend fun setSellVisible(visible: Boolean): Result<Unit, Error> =
    databaseProvider.database()
      .homeActionVisibilityPreferenceQueries
      .awaitTransaction {
        setSellVisible(visible)
      }

  override suspend fun clear(): Result<Unit, Error> =
    databaseProvider.database()
      .homeActionVisibilityPreferenceQueries
      .awaitTransaction {
        clear()
      }
}
