package build.wallet.ui.components.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification

@Composable
internal actual fun rememberIsAppOnScreen(): State<Boolean> {
  val isOnScreen = remember {
    mutableStateOf(
      UIApplication.sharedApplication.applicationState !=
        UIApplicationState.UIApplicationStateBackground
    )
  }
  DisposableEffect(Unit) {
    val notificationCenter = NSNotificationCenter.defaultCenter
    val observers = listOf(
      notificationCenter.addObserverForName(
        name = UIApplicationDidEnterBackgroundNotification,
        `object` = null,
        queue = NSOperationQueue.mainQueue
      ) { _ -> isOnScreen.value = false },
      notificationCenter.addObserverForName(
        name = UIApplicationWillEnterForegroundNotification,
        `object` = null,
        queue = NSOperationQueue.mainQueue
      ) { _ -> isOnScreen.value = true }
    )
    onDispose {
      observers.forEach { notificationCenter.removeObserver(it) }
    }
  }
  return isOnScreen
}
