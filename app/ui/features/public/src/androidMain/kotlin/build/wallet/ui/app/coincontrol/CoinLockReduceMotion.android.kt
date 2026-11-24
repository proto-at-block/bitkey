package build.wallet.ui.app.coincontrol

import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun rememberCoinLockReduceMotion(): Boolean {
  val resolver = LocalContext.current.contentResolver
  // Remove animations sets the animator duration scale to 0.
  return remember(resolver) {
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
  }
}
