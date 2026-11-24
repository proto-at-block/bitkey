package build.wallet.ui.components.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

@Composable
internal actual fun rememberIsAppOnScreen(): State<Boolean> {
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val isOnScreen = remember(lifecycle) {
    mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
  }
  DisposableEffect(lifecycle) {
    val observer = LifecycleEventObserver { _, _ ->
      isOnScreen.value = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }
    lifecycle.addObserver(observer)
    onDispose {
      lifecycle.removeObserver(observer)
    }
  }
  return isOnScreen
}
