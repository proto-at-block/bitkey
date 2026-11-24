package build.wallet.ui.app.coincontrol

import androidx.compose.runtime.Composable
import build.wallet.platform.haptics.Haptics
import build.wallet.platform.haptics.HapticsEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The slide-to-lock haptics: ticks that build while sliding, a thunk once letting go would change
 * the lock, and a payoff for the lock change.
 */
internal interface CoinLockHaptics {
  /** One tick while sliding, from 0 (faint) to 1 (strongest). */
  fun tick(intensity: Float)

  /** The handle reached the end, so letting go changes the lock. */
  fun armed()

  /** The customer let go early, and the handle slides back. */
  fun slipBack()

  /** The shackle snaps shut. */
  fun lockSnap()

  /** The coin is locked. */
  fun locked()

  /** The shackle pops open. */
  fun unlockPop()

  /** The coin is unlocked. */
  fun unlocked()
}

@Composable
internal expect fun rememberCoinLockHaptics(): CoinLockHaptics

/**
 * Haptics from the app's [HapticsEffect]s, which don't have intensities, so ticks step up through
 * stronger effects instead.
 */
internal class EffectCoinLockHaptics(
  private val haptics: Haptics?,
  private val scope: CoroutineScope,
) : CoinLockHaptics {
  override fun tick(intensity: Float) =
    vibrate(
      when {
        intensity < 0.35f -> HapticsEffect.Selection
        intensity < 0.6f -> HapticsEffect.LightClick
        intensity < 0.85f -> HapticsEffect.MediumClick
        else -> HapticsEffect.HeavyClick
      }
    )

  override fun armed() = vibrate(HapticsEffect.HeavyClick)

  override fun slipBack() = vibrate(HapticsEffect.LightClick)

  override fun lockSnap() = vibrate(HapticsEffect.HeavyClick)

  override fun locked() = vibrate(HapticsEffect.Success)

  override fun unlockPop() = vibrate(HapticsEffect.MediumClick)

  override fun unlocked() = vibrate(HapticsEffect.LightClick)

  private fun vibrate(effect: HapticsEffect) {
    val haptics = haptics ?: return
    scope.launch { haptics.vibrate(effect) }
  }
}
