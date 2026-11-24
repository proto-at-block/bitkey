package build.wallet.ui.components.layout

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import build.wallet.ui.compose.thenIf

/**
 * Shared sizing for layouts that adapt to wide windows, such as the unfolded iPhone Duo.
 *
 * Layouts measure the width actually available to them (after insets such as the Duo's side
 * status bar gutter), never the device model, so sheets, split views and future devices get the
 * right layout too.
 */
object AdaptiveLayout {
  /** Windows at least this wide use [LayoutWidthClass.Expanded]. Matches the Duo Receive screen. */
  val ExpandedMinWidth: Dp = 700.dp

  /** Widest a single pane grows in a two-pane layout. Extra width centers the panes. */
  val PaneMaxWidth: Dp = 440.dp

  /** Widest a single-column layout grows on an expanded window. */
  val SingleColumnMaxWidth: Dp = 560.dp

  /**
   * Space below the footer buttons in two-pane layouts. The iPhone Duo doesn't reserve the bottom
   * safe-area inset (see [LocalReservesBottomInset]), so this is the whole gap to the bottom edge,
   * matching [OuterPadding].
   */
  val FooterBottomPadding: Dp = 32.dp

  /** Horizontal padding around a two-pane layout. */
  val OuterPadding: Dp = 32.dp

  /**
   * Space between the two panes. Split evenly across the fold, so each pane has the same margin on
   * its fold side as [OuterPadding] gives it on the outer side.
   */
  val PaneGap: Dp = OuterPadding * 2

  /** Smallest space between a pane's content and the buttons pinned below it. */
  val ContentToFooterSpacing: Dp = 32.dp

  /** Widest a two-pane layout grows, including [OuterPadding]. */
  val TwoPaneMaxWidth: Dp = PaneMaxWidth * 2 + PaneGap + OuterPadding * 2
}

/**
 * Whether content keeps clear of the window's bottom safe-area inset. The iPhone Duo reports one,
 * but its home indicator only shows briefly after folding or unfolding, and screens' own bottom
 * margins, like [AdaptiveLayout.FooterBottomPadding], already keep content clear of it. So the app
 * shell turns this off there.
 *
 * A composition local rather than consumed insets, so it also reaches sheets and other popups,
 * which lay out in their own window.
 */
@Suppress("CompositionLocalAllowlist")
val LocalReservesBottomInset = staticCompositionLocalOf { true }

/**
 * Whether iOS shows the status bar in a strip beside the window instead of above it, as on the
 * iPhone Duo. The app shell decides this once, so screens agree with it rather than each checking
 * the window insets their own way. Always false on Android.
 */
@Suppress("CompositionLocalAllowlist")
val LocalHasSideStatusBar = staticCompositionLocalOf { false }

/**
 * The bottom navigation bar inset to pad, or none where [LocalReservesBottomInset] is off. Use in
 * place of `WindowInsets.navigationBars` / `systemBars` for bottom padding.
 */
val WindowInsets.Companion.bottomBar: WindowInsets
  @Composable
  get() = if (LocalReservesBottomInset.current) {
    navigationBars.only(WindowInsetsSides.Bottom)
  } else {
    WindowInsets(0, 0, 0, 0)
  }

enum class LayoutWidthClass {
  /** Every phone, including the folded iPhone Duo. Layouts render as they always have. */
  Compact,

  /** The unfolded iPhone Duo and anything wider. Layouts split into two panes. */
  Expanded,
}

fun layoutWidthClassFor(availableWidth: Dp): LayoutWidthClass =
  if (availableWidth >= AdaptiveLayout.ExpandedMinWidth) {
    LayoutWidthClass.Expanded
  } else {
    LayoutWidthClass.Compact
  }

val BoxWithConstraintsScope.layoutWidthClass: LayoutWidthClass
  get() = layoutWidthClassFor(maxWidth)

/**
 * Two side-by-side panes for [LayoutWidthClass.Expanded] windows.
 *
 * **Fold-aligned split.** On a folding display (the unfolded iPhone Duo) the panes split at the
 * physical fold, the horizontal center of the window, with [paneGap] centered on the crease.
 * The split is not at the center of the row: the side status bar gutter only narrows one side
 * of the app, so splitting the remaining width in half would put the left pane across the
 * fold. Each pane is capped at [AdaptiveLayout.PaneMaxWidth] and hugs the fold.
 *
 * **Weighted split.** When the window's center doesn't fall inside the row, the panes split the
 * width by [startWeight] and [endWeight], capped at [AdaptiveLayout.TwoPaneMaxWidth] and
 * centered.
 *
 * Assumes the row spans the app's full width (as every caller does), so the fold's position in
 * the row is the window center minus the app's inset on the start side. Measuring the row's
 * on-screen position instead would make the panes reflow during screen transitions.
 *
 * **Full bleed.** With [startFullBleed], the start pane runs edge to edge from the start of the row
 * to the fold (or the middle of the gap), with no outer padding or cap. Use it for full-screen
 * media such as video; the end pane keeps its normal margins.
 *
 * The panes fill the row's height when it's bounded (and wrap the taller pane inside a vertical
 * scroll). By convention [start] holds context (header, media, summary) and [end] holds the
 * content and actions.
 */
@Composable
fun TwoPaneRow(
  modifier: Modifier = Modifier,
  startWeight: Float = 1f,
  endWeight: Float = 1f,
  outerPadding: Dp = AdaptiveLayout.OuterPadding,
  paneGap: Dp = AdaptiveLayout.PaneGap,
  startFullBleed: Boolean = false,
  start: @Composable BoxScope.() -> Unit,
  end: @Composable BoxScope.() -> Unit,
) {
  val foldFromRowStartPx = foldFromRowStartPx()

  Layout(
    modifier = modifier.fillMaxSize(),
    content = {
      Box(content = start)
      Box(content = end)
    }
  ) { measurables, constraints ->
    val rowWidth = constraints.maxWidth
    val gapPx = paneGap.roundToPx()
    val split = splitPanes(
      rowWidth = rowWidth,
      foldFromRowStartPx = foldFromRowStartPx,
      outerPx = outerPadding.roundToPx(),
      gapPx = gapPx,
      paneMaxPx = AdaptiveLayout.PaneMaxWidth.roundToPx(),
      twoPaneMaxPx = AdaptiveLayout.TwoPaneMaxWidth.roundToPx(),
      startWeight = startWeight,
      endWeight = endWeight
    )
    var startX = split.startX
    var startWidth = split.startWidth
    val endX = split.endX
    val endWidth = split.endWidth
    if (startFullBleed) {
      startWidth = endX - gapPx / 2
      startX = 0
    }

    fun paneConstraints(width: Int) =
      if (constraints.hasBoundedHeight) {
        Constraints.fixed(width.coerceAtLeast(0), constraints.maxHeight)
      } else {
        Constraints(minWidth = width.coerceAtLeast(0), maxWidth = width.coerceAtLeast(0))
      }

    val startPlaceable = measurables[0].measure(paneConstraints(startWidth))
    val endPlaceable = measurables[1].measure(paneConstraints(endWidth))
    val height = if (constraints.hasBoundedHeight) {
      constraints.maxHeight
    } else {
      maxOf(startPlaceable.height, endPlaceable.height)
    }

    layout(rowWidth, height) {
      startPlaceable.placeRelative(startX, 0)
      endPlaceable.placeRelative(endX, 0)
    }
  }
}

/**
 * Where the end pane of a full-width [TwoPaneRow] with default spacing sits, for overlays that
 * aren't laid out inside one, such as sheets and toasts. [start] is measured from the start of a
 * row [rowWidth] wide that begins at the app's start inset, as [TwoPaneRow] assumes.
 */
@Immutable
data class TwoPaneEndPane(
  val start: Dp,
  val width: Dp,
)

@Composable
fun twoPaneEndPane(rowWidth: Dp): TwoPaneEndPane {
  val foldFromRowStartPx = foldFromRowStartPx()
  return with(LocalDensity.current) {
    val split = splitPanes(
      rowWidth = rowWidth.roundToPx(),
      foldFromRowStartPx = foldFromRowStartPx,
      outerPx = AdaptiveLayout.OuterPadding.roundToPx(),
      gapPx = AdaptiveLayout.PaneGap.roundToPx(),
      paneMaxPx = AdaptiveLayout.PaneMaxWidth.roundToPx(),
      twoPaneMaxPx = AdaptiveLayout.TwoPaneMaxWidth.roundToPx(),
      startWeight = 1f,
      endWeight = 1f
    )
    TwoPaneEndPane(start = split.endX.toDp(), width = split.endWidth.toDp())
  }
}

/**
 * How far to shift content centered across the app's full width so it centers on the fold (the
 * window's center) instead. The two differ when a side status bar insets the app, as on the
 * unfolded iPhone Duo. Zero on compact windows.
 */
@Composable
fun foldCenterOffset(): Dp {
  val density = LocalDensity.current
  val windowWidthPx = LocalWindowInfo.current.containerSize.width
  if (layoutWidthClassFor(with(density) { windowWidthPx.toDp() }) != LayoutWidthClass.Expanded) {
    return 0.dp
  }
  // The app pins LTR.
  val leftPx = WindowInsets.safeDrawing.getLeft(density, LayoutDirection.Ltr)
  val rightPx = WindowInsets.safeDrawing.getRight(density, LayoutDirection.Ltr)
  return with(density) { ((rightPx - leftPx) / 2f).toDp() }
}

/** The app's inset on the start side of the window, such as a side status bar. */
@Composable
fun appStartInset(): Dp {
  val layoutDirection = LocalLayoutDirection.current
  val density = LocalDensity.current
  val insetPx = when (layoutDirection) {
    LayoutDirection.Ltr -> WindowInsets.safeDrawing.getLeft(density, layoutDirection)
    LayoutDirection.Rtl -> WindowInsets.safeDrawing.getRight(density, layoutDirection)
  }
  return with(density) { insetPx.toDp() }
}

/** The fold (the window's horizontal center) measured from the start of a full-width row. */
@Composable
private fun foldFromRowStartPx(): Float {
  val windowWidthPx = LocalWindowInfo.current.containerSize.width
  val startInsetPx = with(LocalDensity.current) { appStartInset().toPx() }
  return windowWidthPx / 2f - startInsetPx
}

private class PaneSplit(
  val startX: Int,
  val startWidth: Int,
  val endX: Int,
  val endWidth: Int,
)

/** The pane positions described on [TwoPaneRow], in pixels from the start of the row. */
private fun splitPanes(
  rowWidth: Int,
  foldFromRowStartPx: Float,
  outerPx: Int,
  gapPx: Int,
  paneMaxPx: Int,
  twoPaneMaxPx: Int,
  startWeight: Float,
  endWeight: Float,
): PaneSplit {
  val foldIsInsideRow = foldFromRowStartPx - gapPx / 2f >= outerPx + gapPx &&
    foldFromRowStartPx + gapPx / 2f <= rowWidth - outerPx - gapPx

  return if (foldIsInsideRow) {
    val startPaneEnd = (foldFromRowStartPx - gapPx / 2f).toInt()
    val startWidth = minOf(startPaneEnd - outerPx, paneMaxPx)
    val endX = (foldFromRowStartPx + gapPx / 2f).toInt()
    PaneSplit(
      startX = startPaneEnd - startWidth,
      startWidth = startWidth,
      endX = endX,
      endWidth = minOf(rowWidth - outerPx - endX, paneMaxPx)
    )
  } else {
    val cappedRowWidth = minOf(rowWidth, twoPaneMaxPx)
    val panesWidth = (cappedRowWidth - outerPx * 2 - gapPx).coerceAtLeast(0)
    val startWidth = (panesWidth * startWeight / (startWeight + endWeight)).toInt()
    val startX = (rowWidth - cappedRowWidth) / 2 + outerPx
    PaneSplit(
      startX = startX,
      startWidth = startWidth,
      endX = startX + startWidth + gapPx,
      endWidth = panesWidth - startWidth
    )
  }
}

/**
 * Caps content at [AdaptiveLayout.SingleColumnMaxWidth] and centers it horizontally. Use for
 * layouts that stay one column on expanded windows (header-only forms, lists).
 */
fun Modifier.singleColumnWidth(maxWidth: Dp = AdaptiveLayout.SingleColumnMaxWidth): Modifier =
  this
    .fillMaxWidth()
    .wrapContentWidth(Alignment.CenterHorizontally)
    .widthIn(max = maxWidth)

/**
 * A pane with content and buttons, usually the end pane of a [TwoPaneRow]. [content] is anchored
 * to the top and [footer] is pinned to the bottom of the pane. Content taller than the pane
 * scrolls above the footer and fades into [background] where it meets it.
 *
 * [bottomPadding] goes below the footer. Without a footer it goes inside the scroll instead, so a
 * long list runs to the bottom edge and only comes to rest that far above it. [contentTopPadding]
 * also scrolls with the content, for lining its top up with the other pane.
 */
@Composable
fun TwoPaneContentWithFooter(
  background: Color,
  footer: (@Composable ColumnScope.() -> Unit)?,
  modifier: Modifier = Modifier,
  scrollState: ScrollState = rememberScrollState(),
  horizontalAlignment: Alignment.Horizontal = Alignment.Start,
  verticalArrangement: Arrangement.Vertical = Arrangement.Top,
  footerTopPadding: Dp = AdaptiveLayout.ContentToFooterSpacing,
  bottomPadding: Dp = AdaptiveLayout.FooterBottomPadding,
  contentTopPadding: Dp = 0.dp,
  content: @Composable ColumnScope.() -> Unit,
) {
  Column(
    modifier = modifier
      .fillMaxSize()
      .thenIf(footer != null) { Modifier.padding(bottom = bottomPadding) }
  ) {
    Box(
      modifier = Modifier
        .weight(1f)
        .fillMaxWidth()
    ) {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .verticalScroll(scrollState)
          .padding(top = contentTopPadding)
          .thenIf(footer == null) { Modifier.padding(bottom = bottomPadding) }
          // Lets the end of the content scroll clear of the fade above the footer.
          .thenIf(footer != null) { Modifier.padding(bottom = ContentFadeHeight) },
        horizontalAlignment = horizontalAlignment,
        verticalArrangement = verticalArrangement,
        content = content
      )
      if (footer != null) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .height(ContentFadeHeight)
            .align(Alignment.BottomCenter)
            .background(remember(background) { Brush.verticalGradient(listOf(Color.Transparent, background)) })
        )
      }
    }
    footer?.let {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = footerTopPadding),
        content = it
      )
    }
  }
}

private val ContentFadeHeight: Dp = 12.dp
