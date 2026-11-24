package build.wallet.ui.app.coincontrol

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled

@Composable
internal actual fun rememberCoinLockReduceMotion(): Boolean =
  remember { UIAccessibilityIsReduceMotionEnabled() }
