package build.wallet.ui.app.coincontrol

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import app.cash.molecule.RecompositionMode
import app.cash.molecule.moleculeFlow
import app.cash.turbine.Event
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainOnly
import kotlinx.coroutines.delay

class CoinLockConfirmationTests : FunSpec({
  /** The slider's model, which the test changes the way the screen would. */
  class Screen(
    isLocked: Boolean,
    val showsPadlock: Boolean = false,
  ) {
    val isLocked = mutableStateOf(isLocked)
    val isConfirmingUnlock = mutableStateOf(false)
    val isEnabled = mutableStateOf(true)

    fun model() =
      CoinLockSliderModel(
        isLocked = isLocked.value,
        isConfirmingUnlock = isConfirmingUnlock.value,
        isEnabled = isEnabled.value,
        showsPadlock = showsPadlock,
        onLockedChange = {}
      )

    fun change(block: Screen.() -> Unit) = Snapshot.withMutableSnapshot { block() }
  }

  fun confirmations(
    screen: Screen,
    gesture: CoinLockGesture,
  ) = moleculeFlow(RecompositionMode.Immediate) {
    val model = screen.model()
    // As the slider does, so the gesture learns when the screen answers a change.
    SideEffect { gesture.settle(model) }
    rememberCoinLockConfirmation(model = model, gesture = gesture)
  }

  test("once a lock the slider asked for saves, it says Locked, then Slide to unlock again") {
    val screen = Screen(isLocked = false)
    val gesture = CoinLockGesture(initialPosition = 0f)
    confirmations(screen, gesture).test {
      awaitUntil { it == null }
      gesture.requestFlip(screen.model())
      screen.change {
        isLocked.value = true
        isEnabled.value = false
      }
      // Nothing until it saves.
      delay(100)
      screen.change { isEnabled.value = true }
      awaitUntil { it == true }
      awaitUntil { it == null }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("once an unlock the slider asked for is confirmed and saves, it says Unlocked") {
    val screen = Screen(isLocked = true)
    val gesture = CoinLockGesture(initialPosition = 1f)
    confirmations(screen, gesture).test {
      awaitUntil { it == null }
      gesture.requestFlip(screen.model())
      screen.change { isConfirmingUnlock.value = true }
      delay(100)
      screen.change {
        isConfirmingUnlock.value = false
        isLocked.value = false
        isEnabled.value = false
      }
      delay(100)
      screen.change { isEnabled.value = true }
      awaitUntil { it == false }
      awaitUntil { it == null }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a change from elsewhere, such as a sync, says nothing") {
    val screen = Screen(isLocked = false)
    val gesture = CoinLockGesture(initialPosition = 0f)
    confirmations(screen, gesture).test {
      screen.change { isLocked.value = true }
      delay(200)
      remainingConfirmations().shouldContainOnly(null)
    }
  }

  test("a lock that fails to save says nothing, even when the coin locks later from elsewhere") {
    val screen = Screen(isLocked = false)
    val gesture = CoinLockGesture(initialPosition = 0f)
    confirmations(screen, gesture).test {
      gesture.requestFlip(screen.model())
      screen.change {
        isLocked.value = true
        isEnabled.value = false
      }
      delay(100)
      screen.change {
        isLocked.value = false
        isEnabled.value = true
      }
      delay(100)
      screen.change { isLocked.value = true }
      delay(200)
      remainingConfirmations().shouldContainOnly(null)
    }
  }

  test("with the padlock, the slider says nothing, since the padlock plays the change") {
    val screen = Screen(isLocked = false, showsPadlock = true)
    val gesture = CoinLockGesture(initialPosition = 0f)
    confirmations(screen, gesture).test {
      gesture.requestFlip(screen.model())
      screen.change {
        isLocked.value = true
        isEnabled.value = false
      }
      delay(100)
      screen.change { isEnabled.value = true }
      delay(200)
      remainingConfirmations().shouldContainOnly(null)
    }
  }
})

private suspend fun ReceiveTurbine<Boolean?>.awaitUntil(matches: (Boolean?) -> Boolean) {
  while (!matches(awaitItem())) Unit
}

private suspend fun ReceiveTurbine<Boolean?>.remainingConfirmations(): List<Boolean?> =
  cancelAndConsumeRemainingEvents().filterIsInstance<Event.Item<Boolean?>>().map { it.value }
