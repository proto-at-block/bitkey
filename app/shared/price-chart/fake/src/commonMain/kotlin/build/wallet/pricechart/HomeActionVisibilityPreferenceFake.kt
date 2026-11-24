package build.wallet.pricechart

import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.MutableStateFlow

class HomeActionVisibilityPreferenceFake : HomeActionVisibilityPreference {
  override val isBuyVisible = MutableStateFlow(true)
  override val isSellVisible = MutableStateFlow(true)

  override suspend fun setBuyVisible(visible: Boolean): Result<Unit, Error> {
    isBuyVisible.value = visible
    return Ok(Unit)
  }

  override suspend fun setSellVisible(visible: Boolean): Result<Unit, Error> {
    isSellVisible.value = visible
    return Ok(Unit)
  }

  override suspend fun clear(): Result<Unit, Error> {
    isBuyVisible.value = true
    isSellVisible.value = true
    return Ok(Unit)
  }
}
