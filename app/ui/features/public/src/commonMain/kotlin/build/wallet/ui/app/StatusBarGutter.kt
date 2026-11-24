package build.wallet.ui.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import build.wallet.platform.device.DevicePlatform
import build.wallet.ui.compose.thenIf
import build.wallet.ui.components.layout.LocalHasSideStatusBar
import build.wallet.ui.components.layout.LocalReservesBottomInset

/**
 * Paints the area behind a status bar that sits beside the window, not above it.
 *
 * On the iPhone Duo, iOS puts the status bar in a vertical strip on the side of the display and
 * reports it as a horizontal safe-area inset. Unfolded, there's no top inset; folded, there's a top
 * inset too. Each screen keeps its own content clear of the strip with [SideStatusBarInsets]; this
 * paints what's around them. The gutter matches [screenBackgroundColor], so the status bar sits on
 * the screen's own background.
 *
 * [backgroundColor] fills the app's area behind its screens. With [extendUnderSideStatusBar], for
 * the current screen, it runs under the status bar too. That only moves color, never a screen, so
 * screens keep their shape while they transition.
 *
 * This only applies on iOS. Android's horizontal insets are display cutouts and navigation bars,
 * not a status bar. Everywhere else this only fills [backgroundColor].
 */
@Composable
internal fun StatusBarGutter(
  screenBackgroundColor: Color,
  backgroundColor: Color,
  extendUnderSideStatusBar: Boolean,
  modifier: Modifier = Modifier,
  content: @Composable BoxScope.() -> Unit,
) {
  val hasSideStatusBar = hasSideStatusBar()
  // Only unfolded is the status bar beside the app instead of above it. Folded, the status bar
  // also reserves the top inset and the home indicator stays, so layouts keep their phone margins.
  val hasStatusBarOnlyBeside = hasSideStatusBar &&
    WindowInsets.statusBars.getTop(LocalDensity.current) == 0
  // Fades with the screen transition instead of switching ahead of it, read as it's drawn so the
  // fade doesn't recompose the screen.
  val gutterColor = animateColorAsState(targetValue = screenBackgroundColor)

  Box(
    modifier = modifier
      .fillMaxSize()
      .thenIf(hasSideStatusBar) { Modifier.drawBehind { drawRect(gutterColor.value) } }
  ) {
    Box(
      modifier = Modifier
        .fillMaxSize()
        .thenIf(hasSideStatusBar && !extendUnderSideStatusBar) {
          Modifier.windowInsetsPadding(horizontalSafeDrawing())
        }
        .background(backgroundColor)
    )
    // The home indicator only shows briefly, after folding or unfolding, and screens' own bottom
    // margins already keep content clear of it, so the bottom inset isn't reserved.
    CompositionLocalProvider(
      LocalReservesBottomInset provides !hasStatusBarOnlyBeside,
      LocalHasSideStatusBar provides hasStatusBarOnlyBeside
    ) {
      content()
    }
  }
}

/**
 * Keeps a screen's [content] out of a status bar beside the window (see [StatusBarGutter]). It's
 * inset horizontally and the horizontal insets are consumed, so descendants don't pad them a
 * second time. Applied to each screen, so a screen keeps its own shape while it transitions to or
 * from one that differs.
 *
 * With [extendUnderSideStatusBar], for full-screen media or a card that runs under the status bar,
 * [content] runs under it instead and the insets are left for it to keep its own content clear.
 */
@Composable
internal fun SideStatusBarInsets(
  extendUnderSideStatusBar: Boolean,
  content: @Composable BoxScope.() -> Unit,
) {
  Box(
    modifier = Modifier
      .fillMaxSize()
      .thenIf(hasSideStatusBar() && !extendUnderSideStatusBar) {
        Modifier.windowInsetsPadding(horizontalSafeDrawing())
      },
    content = content
  )
}

@Composable
private fun horizontalSafeDrawing(): WindowInsets =
  WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)

/**
 * Whether the status bar sits beside the window: there's a horizontal safe-area inset on iOS. The
 * app is portrait-only on other iPhones, so a horizontal inset on iOS is the Duo's status bar
 * strip, folded or unfolded.
 */
@Composable
private fun hasSideStatusBar(): Boolean {
  if (LocalDeviceInfo.current.devicePlatform != DevicePlatform.IOS) return false
  val density = LocalDensity.current
  val layoutDirection = LocalLayoutDirection.current
  val safeDrawing = WindowInsets.safeDrawing
  return safeDrawing.getRight(density, layoutDirection) > 0 ||
    safeDrawing.getLeft(density, layoutDirection) > 0
}
