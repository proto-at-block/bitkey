package build.wallet.ui.app.coincontrol

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

class CoinLockGestureTests : FunSpec({
  fun sliderModel(
    isLocked: Boolean = false,
    isConfirmingUnlock: Boolean = false,
    isEnabled: Boolean = true,
    onLockedChange: (Boolean) -> Unit = {},
  ) = CoinLockSliderModel(
    isLocked = isLocked,
    isConfirmingUnlock = isConfirmingUnlock,
    isEnabled = isEnabled,
    showsPadlock = true,
    onLockedChange = onLockedChange
  )

  test("the handle waits at the locked end until the screen answers the lock") {
    val gesture = CoinLockGesture(initialPosition = 0f)
    var requested: Boolean? = null
    val model = sliderModel(onLockedChange = { requested = it })

    gesture.requestFlip(model)
    gesture.settle(model)

    requested shouldBe true
    gesture.targetFor(model) shouldBe 1f
  }

  test("a lock that shows keeps the handle at the locked end and its flourish armed") {
    val gesture = CoinLockGesture(initialPosition = 0f)
    gesture.requestFlip(sliderModel())

    val saving = sliderModel(isLocked = true, isEnabled = false)
    gesture.settle(saving)

    gesture.targetFor(saving) shouldBe 1f
    gesture.pendingTarget.shouldBeNull()
    gesture.armedFor shouldBe true
  }

  test("a lock that fails before it shows sends the handle back and disarms the flourish") {
    val gesture = CoinLockGesture(initialPosition = 0f)
    gesture.requestFlip(sliderModel())

    // The save failed before the screen redrew, so the next model looks like the one before.
    val rolledBack = sliderModel()
    gesture.targetFor(rolledBack) shouldBe 0f
    gesture.settle(rolledBack)

    gesture.pendingTarget.shouldBeNull()
    gesture.armedFor.shouldBeNull()
    gesture.targetFor(rolledBack) shouldBe 0f
  }

  test("asking to unlock waits at the unlocked end while the sheet is up") {
    val gesture = CoinLockGesture(initialPosition = 1f)
    gesture.requestFlip(sliderModel(isLocked = true))

    val confirming = sliderModel(isLocked = true, isConfirmingUnlock = true)
    gesture.settle(confirming)

    gesture.targetFor(confirming) shouldBe 0f
    gesture.armedFor shouldBe false
  }

  test("canceling the unlock sheet sends the handle back and disarms the flourish") {
    val gesture = CoinLockGesture(initialPosition = 1f)
    gesture.requestFlip(sliderModel(isLocked = true))
    gesture.settle(sliderModel(isLocked = true, isConfirmingUnlock = true))

    val canceled = sliderModel(isLocked = true)
    gesture.settle(canceled)

    gesture.targetFor(canceled) shouldBe 1f
    gesture.armedFor.shouldBeNull()
  }
})
