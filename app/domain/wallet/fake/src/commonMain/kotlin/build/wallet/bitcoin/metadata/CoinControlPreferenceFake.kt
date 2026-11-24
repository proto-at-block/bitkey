package build.wallet.bitcoin.metadata

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

class CoinControlPreferenceFake : CoinControlPreference {
  val enabled = MutableStateFlow(false)

  /** When set, [set] fails with it and leaves the preference as it was. */
  var setError: Error? = null

  /** When set, [set] waits for it to complete before saving, like a slow write. */
  var setGate: CompletableDeferred<Unit>? = null

  override fun isEnabled(): Flow<Boolean> = enabled

  override suspend fun set(enabled: Boolean): Result<Unit, Error> {
    setGate?.await()
    setError?.let { return Err(it) }
    this.enabled.value = enabled
    return Ok(Unit)
  }

  override suspend fun clear(): Result<Unit, Error> {
    enabled.value = false
    return Ok(Unit)
  }

  fun reset() {
    enabled.value = false
    setError = null
    setGate = null
  }
}
