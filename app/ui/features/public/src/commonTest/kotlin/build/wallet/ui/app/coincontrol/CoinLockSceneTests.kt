package build.wallet.ui.app.coincontrol

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.shouldBe

class CoinLockSceneTests : FunSpec({
  val progresses = listOf(0.1f, 0.5f, 0.9f, 1f)

  test("with reduced motion, sliding to unlock holds the shackle open") {
    progresses.map { scrubFrame(isLocked = true, progress = it, reduceMotion = true).shackle }
      .shouldContainOnly(1f)
  }

  test("with reduced motion, sliding to lock holds the shackle shut") {
    progresses.map { scrubFrame(isLocked = false, progress = it, reduceMotion = true).shackle }
      .shouldContainOnly(0f)
  }

  test("with reduced motion, the padlock fades in as the customer slides") {
    scrubFrame(isLocked = false, progress = 0.5f, reduceMotion = true).padlockAlpha shouldBe 0.5f
  }

  test("a quick save doesn't move the padlock") {
    val frame = lockFlourishFrame(fraction = 0f, reduceMotion = false)
    frame.pulsedBy(pulse = 0f, reduceMotion = false) shouldBe frame
  }

  test("while a slow save breathes, the padlock grows and dims") {
    val frame = lockFlourishFrame(fraction = 0f, reduceMotion = false)
    val pulsed = frame.pulsedBy(pulse = 1f, reduceMotion = false)
    (pulsed.scale > frame.scale) shouldBe true
    (pulsed.keyholeScale > frame.keyholeScale) shouldBe true
    (pulsed.padlockAlpha < frame.padlockAlpha) shouldBe true
  }

  test("with reduced motion, a slow save only dims the padlock, without moving it") {
    val frame = lockFlourishFrame(fraction = 0f, reduceMotion = true)
    val pulsed = frame.pulsedBy(pulse = 1f, reduceMotion = true)
    pulsed.copy(padlockAlpha = frame.padlockAlpha) shouldBe frame
    (pulsed.padlockAlpha < frame.padlockAlpha) shouldBe true
  }
})
