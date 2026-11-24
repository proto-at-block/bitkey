package build.wallet.bitcoin.metadata

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

class CoinControlGateFake : CoinControlGate {
  /** Whether coin control is on. On by default, so screens behind it can be tested directly. */
  val on = MutableStateFlow(true)

  override fun isOn(): Flow<Boolean> = on

  override suspend fun isOnNow(): Boolean = on.first()

  fun reset() {
    on.value = true
  }
}
