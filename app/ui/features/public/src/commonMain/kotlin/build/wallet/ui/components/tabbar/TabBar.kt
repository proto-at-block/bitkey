package build.wallet.ui.components.tabbar

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.core.Icon
import build.wallet.ui.components.icon.Icon
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.LocalReservesBottomInset
import build.wallet.ui.components.layout.bottomBar
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.theme.WalletTheme

@Composable
fun TabBar(
  modifier: Modifier = Modifier,
  selectedIndex: Int,
  tabCount: Int,
  tabs: @Composable RowScope.() -> Unit,
) {
  val gradientBackground = WalletTheme.colors.background
  val gradient =
    Brush.verticalGradient(
      colorStops =
        arrayOf(
          0f to Color.Transparent,
          0.4f to gradientBackground.copy(alpha = 0.60f),
          1f to gradientBackground.copy(alpha = 1.0f)
        )
    )
  Box(
    modifier = modifier
      .fillMaxWidth()
      // Present the floating tab bar as its own accessibility container so
      // VoiceOver traverses it independently of the ScrollView it overlays,
      // and prioritize it in traversal order (like a native UITabBar) so users
      // don't have to swipe through the entire scrollable content — which also
      // scrolls the viewport and drops focus — to reach it (BKW-719).
      .semantics {
        isTraversalGroup = true
        traversalIndex = -1f
      }
  ) {
    Canvas(
      modifier = Modifier.fillMaxWidth().height(tabBarHeight()),
      onDraw = {
        drawRect(gradient)
      }
    )
    TabBarPill(
      modifier =
        Modifier
          .align(Alignment.TopCenter)
          .padding(top = PILL_TOP_PADDING)
          // Consume taps on the pill background so they don't fall through to
          // the content behind it. Deliberately `pointerInput` and not
          // `clickable(false)`: a disabled clickable adds a disabled semantics
          // node over the pill that VoiceOver merges into a single "dimmed"
          // element, blocking focus on the tabs inside (BKW-719).
          .pointerInput(Unit) {
            detectTapGestures {}
          },
      selectedIndex = selectedIndex,
      tabCount = tabCount
    ) {
      tabs()
    }
  }
}

/**
 * Height of [TabBar], including the bottom navigation bar inset. The height is fixed (the pill
 * sits inside the gradient), so screens can reserve room for the bar without measuring it.
 *
 * Without a bottom inset to sit above (the unfolded iPhone Duo, see [LocalReservesBottomInset]),
 * the pill rests the standard bottom margin above the edge, and the gradient fills the space
 * behind it.
 */
/**
 * Space below a tab screen's content when the tabs are in the system's vertical bar instead of
 * [TabBar]: the standard bottom margin, kept above the bottom inset where one is reserved (the
 * folded iPhone Duo).
 */
@Composable
fun verticalBarTabsBottomPadding(): Dp =
  AdaptiveLayout.FooterBottomPadding + WindowInsets.bottomBar.asPaddingValues().calculateBottomPadding()

@Composable
fun tabBarHeight(): Dp =
  if (LocalReservesBottomInset.current) {
    TAB_BAR_HEIGHT + WindowInsets.bottomBar.asPaddingValues().calculateBottomPadding()
  } else {
    PILL_TOP_PADDING + PILL_HEIGHT + AdaptiveLayout.FooterBottomPadding
  }

private val TAB_BAR_HEIGHT = 75.dp
private val PILL_TOP_PADDING = 10.dp

/** Height of [TabBarPill] on Android and iOS. */
private val PILL_HEIGHT = 60.dp

@Composable
fun Tab(
  icon: Icon,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  badged: Boolean = false,
  contentDescription: String? = null,
) {
  Box(
    modifier = modifier
      .selectable(
        selected = selected,
        interactionSource = MutableInteractionSource(),
        indication = null,
        role = Role.Tab,
        onClick = onClick
      )
      .semantics {
        if (contentDescription != null) {
          this.contentDescription = contentDescription
        }
      }
  ) {
    Icon(
      icon = icon,
      size = IconSize.Small,
      color = if (selected) WalletTheme.colors.foreground else WalletTheme.colors.foreground30
    )

    if (badged) {
      val badgeColor = WalletTheme.colors.warningForeground
      val badgeBorder = WalletTheme.colors.tabBarBackground
      Canvas(modifier = Modifier.align(Alignment.TopEnd).padding(4.dp)) {
        drawCircle(
          color = badgeColor,
          radius = 6.dp.toPx()
        )

        drawCircle(
          color = badgeBorder,
          radius = 6.dp.toPx(),
          style = Stroke(width = 2.dp.toPx())
        )
      }
    }
  }
}
