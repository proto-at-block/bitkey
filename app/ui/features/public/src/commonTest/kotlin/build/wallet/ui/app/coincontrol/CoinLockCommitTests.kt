package build.wallet.ui.app.coincontrol

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import app.cash.molecule.RecompositionMode
import app.cash.molecule.moleculeFlow
import app.cash.turbine.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly

class CoinLockCommitTests : FunSpec({
  test("after locking, sliding again asks to unlock") {
    val requested = mutableListOf<Boolean>()
    val isLocked = mutableStateOf(false)
    val gesture = CoinLockGesture(initialPosition = 0f)
    moleculeFlow(RecompositionMode.Immediate) {
      rememberCoinLockCommit(
        model = CoinLockSliderModel(
          isLocked = isLocked.value,
          isConfirmingUnlock = false,
          isEnabled = true,
          showsPadlock = true,
          onLockedChange = { requested += it }
        ),
        gesture = gesture
      )
    }.test {
      awaitItem().invoke()
      Snapshot.withMutableSnapshot { isLocked.value = true }
      awaitItem().invoke()
      requested.shouldContainExactly(true, false)
    }
  }

  test("after unlocking, sliding again asks to lock rather than to confirm an unlock") {
    val requested = mutableListOf<Boolean>()
    val isLocked = mutableStateOf(true)
    val gesture = CoinLockGesture(initialPosition = 1f)
    moleculeFlow(RecompositionMode.Immediate) {
      rememberCoinLockCommit(
        model = CoinLockSliderModel(
          isLocked = isLocked.value,
          isConfirmingUnlock = false,
          isEnabled = true,
          showsPadlock = true,
          onLockedChange = { requested += it }
        ),
        gesture = gesture
      )
    }.test {
      awaitItem().invoke()
      Snapshot.withMutableSnapshot { isLocked.value = false }
      awaitItem().invoke()
      requested.shouldContainExactly(false, true)
    }
  }
})
