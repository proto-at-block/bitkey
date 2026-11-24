package build.wallet.ui.app.coincontrol

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.ui.compose.LocalHaptics

@Composable
internal actual fun rememberCoinLockHaptics(): CoinLockHaptics {
  val haptics = LocalHaptics.current
  val scope = rememberStableCoroutineScope()
  return remember(haptics, scope) { EffectCoinLockHaptics(haptics, scope) }
}
