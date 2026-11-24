package build.wallet.ui.app.coincontrol

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UINotificationFeedbackGenerator
import platform.UIKit.UINotificationFeedbackType

@Composable
internal actual fun rememberCoinLockHaptics(): CoinLockHaptics = remember { IosCoinLockHaptics() }

/**
 * Uses UIKit directly, since its impacts take an intensity, so ticks build smoothly rather than in
 * steps. A rigid impact feels like the handle grinding against teeth.
 */
private class IosCoinLockHaptics : CoinLockHaptics {
  private val ticks = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleRigid)
  private val heavy = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleHeavy)
  private val soft = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleSoft)
  private val notifications = UINotificationFeedbackGenerator()

  init {
    ticks.prepare()
    heavy.prepare()
  }

  override fun tick(intensity: Float) {
    ticks.impactOccurredWithIntensity(intensity.coerceIn(0f, 1f).toDouble())
    ticks.prepare()
  }

  override fun armed() {
    heavy.impactOccurredWithIntensity(1.0)
    heavy.prepare()
  }

  override fun slipBack() = soft.impactOccurredWithIntensity(0.6)

  override fun lockSnap() {
    heavy.impactOccurredWithIntensity(1.0)
    notifications.prepare()
  }

  override fun locked() =
    notifications.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeSuccess)

  override fun unlockPop() = heavy.impactOccurredWithIntensity(0.7)

  override fun unlocked() = soft.impactOccurredWithIntensity(0.8)
}
