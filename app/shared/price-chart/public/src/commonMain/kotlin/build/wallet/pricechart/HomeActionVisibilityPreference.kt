package build.wallet.pricechart

import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.StateFlow

/** Controls which optional money-movement actions are shown on the Home screen. */
interface HomeActionVisibilityPreference {
  val isBuyVisible: StateFlow<Boolean>
  val isSellVisible: StateFlow<Boolean>

  suspend fun setBuyVisible(visible: Boolean): Result<Unit, Error>

  suspend fun setSellVisible(visible: Boolean): Result<Unit, Error>

  suspend fun clear(): Result<Unit, Error>
}
