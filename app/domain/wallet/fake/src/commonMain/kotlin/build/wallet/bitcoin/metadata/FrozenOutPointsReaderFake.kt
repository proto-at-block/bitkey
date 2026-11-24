package build.wallet.bitcoin.metadata

import build.wallet.bdk.bindings.BdkOutPoint
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow

class FrozenOutPointsReaderFake : FrozenOutPointsReader {
  // Null while updates are held back.
  private val updates = MutableStateFlow<Result<Set<BdkOutPoint>, Error>?>(Ok(emptySet()))

  var result: Result<Set<BdkOutPoint>, Error>
    get() = checkNotNull(updates.value) { "Updates are held back, so there's no result yet." }
    set(value) {
      updates.value = value
    }

  /**
   * Holds back updates until the next [result] or [freeze], as if locked coins hadn't been read
   * yet.
   */
  fun holdUpdates() {
    updates.value = null
  }

  /** When set, the next collection of [frozenOutPointsUpdates] throws it instead of emitting. */
  var throwOnNextCollect: Throwable? = null

  fun freeze(vararg outPoints: BdkOutPoint) {
    result = Ok(outPoints.toSet())
  }

  override fun frozenOutPointsUpdates(): Flow<Result<Set<BdkOutPoint>, Error>> =
    flow {
      throwOnNextCollect?.let { error ->
        throwOnNextCollect = null
        throw error
      }
      emitAll(updates.filterNotNull())
    }

  fun reset() {
    result = Ok(emptySet())
    throwOnNextCollect = null
  }
}
