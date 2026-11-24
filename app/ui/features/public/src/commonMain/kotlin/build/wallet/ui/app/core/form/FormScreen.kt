package build.wallet.ui.app.core.form

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentWithReceiverOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import build.wallet.statemachine.core.form.FormMainContentVerticalAlignment
import build.wallet.statemachine.core.form.FormScreenLayoutModel
import build.wallet.statemachine.core.form.RenderContext
import build.wallet.statemachine.core.form.RenderContext.Screen
import build.wallet.ui.components.forms.FormLayout
import build.wallet.ui.components.forms.LocalFormLayout
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.TwoPaneContentWithFooter
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.layout.foldCenterOffset
import build.wallet.ui.components.layout.singleColumnWidth
import build.wallet.ui.components.toolbar.CollapsibleToolbar
import build.wallet.ui.components.toolbar.collapsibleToolbarReservedHeight
import build.wallet.ui.components.toolbar.CollapsibleToolbarTitleCollapseRange
import build.wallet.ui.components.toolbar.EmptyToolbar
import build.wallet.ui.compose.thenIf
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.model.toolbar.largeTitle
import build.wallet.ui.system.BackHandler
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType

/**
 * A slot-based screen for rendering form views.
 *
 * https://www.figma.com/file/aaOrQTgHXp2NpOYCBDoe5E/Wallet-System?node-id=3477%3A4033&t=JWWhnI4XJy2RNvVd-1.
 */
@Composable
fun FormScreen(
  modifier: Modifier = Modifier,
  onBack: (() -> Unit)?,
  renderContext: RenderContext = Screen,
  horizontalPadding: Int = 20,
  headerToMainContentSpacing: Int = 16,
  background: Color = WalletTheme.colors.background,
  toolbarModel: ToolbarModel? = null,
  layout: FormScreenLayoutModel = FormScreenLayoutModel.Legacy,
  toolbarContent: @Composable (() -> Unit)? = null,
  headerContent: @Composable (() -> Unit)? = null,
  mainContent: @Composable (ColumnScope.() -> Unit)? = null,
  footerContent: @Composable (ColumnScope.() -> Unit)? = null,
  hasMainContent: Boolean = mainContent != null,
  /** Replaces [headerContent] in the two-pane layout on expanded windows. */
  twoPaneHeaderContent: @Composable (() -> Unit)? = headerContent,
  /** Replaces [mainContent] in the two-pane layout on expanded windows. */
  twoPaneMainContent: @Composable (ColumnScope.() -> Unit)? = mainContent,
  /** Centers the header vertically in the left pane on expanded windows, for visual-led headers. */
  twoPaneCenterHeader: Boolean = false,
  /** Centers the main content vertically above the footer in the right pane on expanded windows. */
  twoPaneCenterMainContent: Boolean = false,
  /**
   * A title shown as the large title at the top of the left pane on expanded windows, for forms
   * whose only title is in the toolbar. Pair it with a [twoPaneToolbarContent] without the title.
   */
  twoPaneTitle: String? = null,
  /** Replaces [toolbarContent] in the two-pane layout on expanded windows. */
  twoPaneToolbarContent: @Composable (() -> Unit)? = toolbarContent,
  /** Replaces [footerContent] in the two-pane layout on expanded windows. */
  twoPaneFooterContent: @Composable (ColumnScope.() -> Unit)? = footerContent,
) {
  val isFullScreen = renderContext == Screen
  onBack?.let {
    BackHandler(onBack = it)
  }

  val largeTitleLayout = layout as? FormScreenLayoutModel.LargeTitle

  val sharedMainContent = rememberSharedMainContent(mainContent, twoPaneMainContent)
  val compactMainContent = sharedMainContent ?: mainContent
  val expandedMainContent = sharedMainContent ?: twoPaneMainContent

  val compactFormScreen: @Composable (Modifier) -> Unit = { compactModifier ->
    FormScreenCompact(
      modifier = compactModifier,
      isFullScreen = isFullScreen,
      background = background,
      horizontalPadding = horizontalPadding,
      headerToMainContentSpacing = headerToMainContentSpacing,
      toolbarModel = toolbarModel,
      largeTitleLayout = largeTitleLayout,
      toolbarContent = toolbarContent,
      headerContent = headerContent,
      mainContent = compactMainContent,
      footerContent = footerContent
    )
  }

  // Sheets keep their phone layout on every window size.
  if (!isFullScreen) {
    compactFormScreen(modifier)
    return
  }

  BoxWithConstraints(modifier = modifier.background(background)) {
    val largeTitle = toolbarModel?.largeTitle.takeIf { largeTitleLayout != null }
    val startTitle = largeTitle?.title ?: twoPaneTitle
    val hasStartTitle = largeTitle != null || twoPaneTitle != null
    val formLayout = when {
      layoutWidthClass == LayoutWidthClass.Compact -> FormLayout.OneColumn
      // Nothing to put in the right pane. A form with nothing for the left pane still splits,
      // with its left pane left empty.
      !hasMainContent && twoPaneFooterContent == null -> FormLayout.CenteredColumn
      else -> FormLayout.TwoColumns
    }
    CompositionLocalProvider(
      LocalFormLayout provides formLayout,
      LocalIsBesideLargeTitle provides isBesideLargeTitle(formLayout, hasStartTitle)
    ) {
      when (formLayout) {
        FormLayout.OneColumn ->
          compactFormScreen(Modifier.fillMaxSize())
        FormLayout.CenteredColumn ->
          compactFormScreen(
            Modifier
              .fillMaxHeight()
              .singleColumnWidth()
              // Centered on the fold, not the area beside a side status bar.
              .offset(x = foldCenterOffset())
          )
        FormLayout.TwoColumns ->
          FormScreenTwoPane(
            background = background,
            headerToMainContentSpacing = headerToMainContentSpacing.dp,
            centerStartContent = twoPaneCenterHeader,
            centerMainContent = twoPaneCenterMainContent,
            toolbar = {
              if (largeTitleLayout != null) {
                CollapsibleToolbar(
                  toolbarModel = toolbarModel,
                  collapseProgress = { 0f },
                  title = null,
                  horizontalPadding = 0.dp,
                  background = background
                )
              } else {
                // The empty toolbar holds the toolbar's space when a form has none, so content
                // starts at the same height on every two-pane screen. A real toolbar draws over it.
                Box {
                  EmptyToolbar()
                  twoPaneToolbarContent?.invoke()
                }
              }
            },
            startContent = {
              if (hasStartTitle) {
                FormScreenLargeTitleBlock(eyebrow = largeTitle?.eyebrow, title = startTitle)
                if (twoPaneHeaderContent != null) {
                  Spacer(modifier = Modifier.height(headerToMainContentSpacing.dp))
                }
              }
              twoPaneHeaderContent?.invoke()
            },
            mainContentArrangement = largeTitleLayout?.let {
              Arrangement.spacedBy(it.contentSpacing.dp)
            } ?: Arrangement.Top,
            // Lines the main content up with the top of the large title in the other pane.
            mainContentTopPadding = if (hasStartTitle) FormScreenLargeTitleTopSpacing else 0.dp,
            mainContent = expandedMainContent,
            footerContent = twoPaneFooterContent
          )
      }
    }
  }
}

/**
 * Folding or unfolding switches between the one- and two-column layouts. Main content both use
 * moves between them instead of starting over, so it keeps its state, and a focused text field
 * takes its focus back (see LocalFormLayout). Null when the two layouts have different content.
 */
@Composable
private fun rememberSharedMainContent(
  mainContent: @Composable (ColumnScope.() -> Unit)?,
  twoPaneMainContent: @Composable (ColumnScope.() -> Unit)?,
): (@Composable ColumnScope.() -> Unit)? {
  val currentMainContent by rememberUpdatedState(mainContent)
  val movableMainContent = remember {
    movableContentWithReceiverOf<ColumnScope> { currentMainContent?.invoke(this) }
  }
  return movableMainContent.takeIf { mainContent != null && twoPaneMainContent === mainContent }
}

@Composable
private fun FormScreenCompact(
  isFullScreen: Boolean,
  background: Color,
  horizontalPadding: Int,
  headerToMainContentSpacing: Int,
  toolbarModel: ToolbarModel?,
  largeTitleLayout: FormScreenLayoutModel.LargeTitle?,
  toolbarContent: @Composable (() -> Unit)?,
  headerContent: @Composable (() -> Unit)?,
  mainContent: @Composable (ColumnScope.() -> Unit)?,
  footerContent: @Composable (ColumnScope.() -> Unit)?,
  modifier: Modifier = Modifier,
) {
  if (largeTitleLayout != null) {
    FormScreenLargeTitle(
      modifier = modifier,
      isFullScreen = isFullScreen,
      background = background,
      horizontalPadding = horizontalPadding.dp,
      headerToMainContentSpacing = headerToMainContentSpacing.dp,
      toolbarModel = toolbarModel,
      contentSpacing = largeTitleLayout.contentSpacing.dp,
      isScrollable = largeTitleLayout.scrollable ||
        largeTitleLayout.mainContentVerticalAlignment == FormMainContentVerticalAlignment.TOP,
      mainContentAlignment = largeTitleLayout.mainContentVerticalAlignment,
      headerContent = headerContent,
      mainContent = mainContent,
      footerContent = footerContent
    )
  } else {
    FormScreenLegacy(
      modifier = modifier,
      isFullScreen = isFullScreen,
      background = background,
      horizontalPadding = horizontalPadding,
      headerToMainContentSpacing = headerToMainContentSpacing,
      toolbarContent = toolbarContent,
      headerContent = headerContent,
      mainContent = mainContent,
      footerContent = footerContent
    )
  }
}

/**
 * Expanded-window form layout: the header (and large title) on the left, and the main content
 * with the footer buttons on the right. The header and main content are top aligned (or the header
 * is centered, with [centerStartContent]) and the buttons are pinned to the bottom of the right
 * pane; each pane scrolls on its own. With [centerMainContent], the main content is centered
 * vertically in the space above the buttons instead.
 */
// startContent only changes branches when the header type changes, which is a different
// screen, so it shouldn't keep its state.
@Suppress("ContentSlotReused")
@Composable
private fun FormScreenTwoPane(
  background: Color,
  headerToMainContentSpacing: Dp,
  centerStartContent: Boolean,
  centerMainContent: Boolean,
  toolbar: @Composable () -> Unit,
  startContent: @Composable ColumnScope.() -> Unit,
  mainContentArrangement: Arrangement.Vertical,
  mainContentTopPadding: Dp,
  mainContent: @Composable (ColumnScope.() -> Unit)?,
  footerContent: @Composable (ColumnScope.() -> Unit)?,
) {
  // Bottom of the right pane's main content, for lining up the left pane's visual with it.
  var mainContentBottomPx by remember { mutableStateOf<Int?>(null) }
  // Height the right pane's main content has above the footer. Taller content scrolls.
  var mainContentAreaHeightPx by remember { mutableStateOf<Int?>(null) }
  var toolbarHeightPx by remember { mutableIntStateOf(0) }
  Column(
    modifier = Modifier
      .fillMaxSize()
      .background(background)
      .imePadding()
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .wrapContentWidth(Alignment.CenterHorizontally)
        .widthIn(max = AdaptiveLayout.TwoPaneMaxWidth)
        .padding(horizontal = AdaptiveLayout.OuterPadding)
        .onSizeChanged { toolbarHeightPx = it.height }
    ) {
      toolbar()
    }

    TwoPaneRow(
      modifier = Modifier.weight(1f),
      start = {
        if (centerStartContent && centerMainContent) {
          StartContentAlignedToBottom(
            bottomPx = mainContentBottomPx,
            areaHeightPx = mainContentAreaHeightPx,
            content = startContent
          )
        } else {
          BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            Column(
              modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                // At least the pane's height, so centered content centers in the pane.
                .heightIn(min = maxHeight)
                .thenIf(!centerStartContent) { Modifier.padding(bottom = headerToMainContentSpacing) }
                // Centered on the screen's height rather than the pane's, as if there were no
                // toolbar above it.
                .thenIf(centerStartContent) { Modifier.offset { IntOffset(0, -toolbarHeightPx / 2) } },
              verticalArrangement = if (centerStartContent) Arrangement.Center else Arrangement.Top,
              content = startContent
            )
          }
        }
      },
      end = {
        if (centerMainContent) {
          Column(modifier = Modifier.fillMaxSize().padding(bottom = AdaptiveLayout.FooterBottomPadding)) {
            // The box starts at the top of the pane, so positions in it are from the pane's top.
            // It scrolls when larger text doesn't fit above the footer.
            BoxWithConstraints(
              modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .onSizeChanged { mainContentAreaHeightPx = it.height }
            ) {
              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .verticalScroll(rememberScrollState())
                  .heightIn(min = maxHeight),
                verticalArrangement = Arrangement.Center
              ) {
                Column(
                  modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { mainContentBottomPx = it.boundsInParent().bottom.roundToInt() }
                ) {
                  mainContent?.invoke(this)
                }
              }
            }
            Spacer(modifier = Modifier.height(AdaptiveLayout.ContentToFooterSpacing))
            footerContent?.invoke(this)
          }
        } else {
          TwoPaneContentWithFooter(
            background = background,
            verticalArrangement = mainContentArrangement,
            contentTopPadding = mainContentTopPadding,
            footer = footerContent
          ) {
            mainContent?.invoke(this)
          }
        }
      }
    )
  }
}

/**
 * Places [content] so its bottom sits at [bottomPx] from the top of the pane, lining it up with
 * the bottom of the other pane's content. Both panes start at the same top. Hidden until that
 * position is known, so it doesn't jump from the center on the first frame. Centered instead when
 * the other pane's content is taller than its [areaHeightPx] and scrolls, so its bottom is off
 * screen.
 */
@Composable
private fun StartContentAlignedToBottom(
  bottomPx: Int?,
  areaHeightPx: Int?,
  content: @Composable ColumnScope.() -> Unit,
) {
  Layout(
    modifier = Modifier
      .fillMaxSize()
      .graphicsLayer { alpha = if (bottomPx == null) 0f else 1f },
    content = { Column(content = content) }
  ) { measurables, constraints ->
    val placeable = measurables.single().measure(constraints.copy(minHeight = 0))
    val centeredBottom = (constraints.maxHeight + placeable.height) / 2
    val bottom = bottomPx
      ?.takeIf { areaHeightPx == null || it <= areaHeightPx }
      ?: centeredBottom
    layout(constraints.maxWidth, constraints.maxHeight) {
      placeable.place(0, (bottom - placeable.height).coerceAtLeast(0))
    }
  }
}

@Composable
private fun FormScreenLegacy(
  modifier: Modifier = Modifier,
  isFullScreen: Boolean,
  background: Color,
  horizontalPadding: Int,
  headerToMainContentSpacing: Int,
  toolbarContent: @Composable (() -> Unit)?,
  headerContent: @Composable (() -> Unit)?,
  mainContent: @Composable (ColumnScope.() -> Unit)?,
  footerContent: @Composable (ColumnScope.() -> Unit)?,
) {
  Column(
    modifier =
      modifier
        .background(background)
        .imePadding()
        .thenIf(isFullScreen) {
          Modifier.fillMaxSize()
        }
  ) {
    val contentShadowHeight = 12.dp
    Box(
      modifier = Modifier
        .thenIf(isFullScreen) { Modifier.weight(1F) }
    ) {
      Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
          .thenIf(isFullScreen) { Modifier.matchParentSize() }
          .background(background)
          .verticalScroll(rememberScrollState())
          .padding(bottom = contentShadowHeight)
          .padding(horizontal = horizontalPadding.dp)
      ) {
        if (toolbarContent != null) {
          toolbarContent()
        } else {
          EmptyToolbar()
        }
        headerContent?.invoke()
        Spacer(Modifier.height(headerToMainContentSpacing.dp))
        mainContent?.invoke(this)
      }
      Box(
        modifier =
          Modifier.fillMaxWidth()
            .height(contentShadowHeight)
            .align(Alignment.BottomCenter)
            .background(
              brush = Brush.verticalGradient(
                colors = listOf(Color.Transparent, background)
              )
            )
      ) {}
    }
    footerContent?.let {
      Column(
        modifier =
          Modifier
            .background(background)
            .padding(top = 12.dp, bottom = 28.dp)
            .padding(horizontal = horizontalPadding.dp)
      ) {
        footerContent()
      }
    }
  }
}

@Composable
private fun FormScreenLargeTitle(
  modifier: Modifier = Modifier,
  isFullScreen: Boolean,
  background: Color,
  horizontalPadding: Dp,
  headerToMainContentSpacing: Dp,
  toolbarModel: ToolbarModel?,
  contentSpacing: Dp,
  isScrollable: Boolean,
  mainContentAlignment: FormMainContentVerticalAlignment,
  headerContent: @Composable (() -> Unit)?,
  mainContent: @Composable (ColumnScope.() -> Unit)?,
  footerContent: @Composable (ColumnScope.() -> Unit)?,
) {
  val largeTitle = toolbarModel?.largeTitle
  val eyebrow = largeTitle?.eyebrow
  val title = largeTitle?.title
  Column(
    modifier =
      modifier
        .background(background)
        .imePadding()
        .thenIf(isFullScreen) {
          Modifier.fillMaxSize()
        }
  ) {
    Box(
      modifier = Modifier
        .thenIf(isFullScreen) { Modifier.weight(1F) }
    ) {
      if (isScrollable) {
        FormScreenLargeTitleScrollable(
          isFullScreen = isFullScreen,
          background = background,
          horizontalPadding = horizontalPadding,
          headerToMainContentSpacing = headerToMainContentSpacing,
          toolbarModel = toolbarModel,
          contentSpacing = contentSpacing,
          headerContent = headerContent,
          mainContent = mainContent
        )
      } else {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = horizontalPadding)
        ) {
          Column(
            modifier = Modifier
              .fillMaxSize()
          ) {
            Spacer(modifier = Modifier.height(collapsibleToolbarReservedHeight(toolbarModel)))
            FormScreenLargeTitleBlock(
              eyebrow = eyebrow,
              title = title
            )
            headerContent?.let {
              if (eyebrow != null || title != null) {
                Spacer(modifier = Modifier.height(headerToMainContentSpacing))
              }
              it()
            }

            Box(
              modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(
                  top = if (headerContent != null && mainContent != null) headerToMainContentSpacing else 0.dp,
                  bottom = when (mainContentAlignment) {
                    FormMainContentVerticalAlignment.TOP,
                    FormMainContentVerticalAlignment.BOTTOM,
                    -> FormScreenBottomContentPadding
                    FormMainContentVerticalAlignment.CENTER -> 0.dp
                  }
                ),
              contentAlignment = when (mainContentAlignment) {
                FormMainContentVerticalAlignment.TOP -> Alignment.TopCenter
                FormMainContentVerticalAlignment.CENTER -> Alignment.Center
                FormMainContentVerticalAlignment.BOTTOM -> Alignment.BottomCenter
              }
            ) {
              mainContent?.let { content ->
                Column(
                  modifier = Modifier.fillMaxWidth(),
                  verticalArrangement = Arrangement.spacedBy(contentSpacing),
                  content = content
                )
              }
            }
          }
        }

        CollapsibleToolbar(
          toolbarModel = toolbarModel,
          collapseProgress = { 0f },
          horizontalPadding = horizontalPadding,
          background = background
        )
      }
    }

    footerContent?.let {
      Column(
        modifier =
          Modifier
            .background(background)
            .padding(top = 12.dp, bottom = 28.dp)
            .padding(horizontal = horizontalPadding)
      ) {
        it()
      }
    }
  }
}

@Composable
private fun BoxScope.FormScreenLargeTitleScrollable(
  isFullScreen: Boolean,
  background: Color,
  horizontalPadding: Dp,
  headerToMainContentSpacing: Dp,
  toolbarModel: ToolbarModel?,
  contentSpacing: Dp,
  headerContent: @Composable (() -> Unit)?,
  mainContent: @Composable (ColumnScope.() -> Unit)?,
) {
  val largeTitle = toolbarModel?.largeTitle
  val eyebrow = largeTitle?.eyebrow
  val title = largeTitle?.title
  val scrollState = rememberScrollState()
  val collapseRangePx = with(LocalDensity.current) { CollapsibleToolbarTitleCollapseRange.toPx() }
  val collapseProgress by remember(scrollState, collapseRangePx) {
    derivedStateOf {
      if (collapseRangePx <= 0f) {
        0f
      } else {
        (scrollState.value / collapseRangePx).coerceIn(0f, 1f)
      }
    }
  }

  val contentShadowHeight = 12.dp
  Column(
    modifier = Modifier
      .thenIf(isFullScreen) { Modifier.matchParentSize() }
      .background(background)
      .verticalScroll(scrollState)
      .padding(bottom = contentShadowHeight)
      .padding(horizontal = horizontalPadding)
  ) {
    Spacer(modifier = Modifier.height(collapsibleToolbarReservedHeight(toolbarModel)))
    Column {
      FormScreenLargeTitleBlock(
        eyebrow = eyebrow,
        title = title,
        collapseProgress = { collapseProgress }
      )
      Column(
        modifier = Modifier.padding(
          top = if (eyebrow != null || title != null) headerToMainContentSpacing else 0.dp,
          bottom = FormScreenBottomContentPadding
        )
      ) {
        headerContent?.invoke()
        if (headerContent != null && mainContent != null) {
          Spacer(modifier = Modifier.height(headerToMainContentSpacing))
        }
        mainContent?.let { content ->
          Column(
            verticalArrangement = Arrangement.spacedBy(contentSpacing),
            content = content
          )
        }
      }
    }
  }

  Box(
    modifier =
      Modifier.fillMaxWidth()
        .height(contentShadowHeight)
        .align(Alignment.BottomCenter)
        .background(
          brush = Brush.verticalGradient(
            colors = listOf(Color.Transparent, background)
          )
        )
  ) {}

  CollapsibleToolbar(
    toolbarModel = toolbarModel,
    collapseProgress = { collapseProgress },
    horizontalPadding = horizontalPadding,
    background = background
  )
}

@Composable
internal fun FormScreenLargeTitleBlock(
  eyebrow: String?,
  title: String?,
  collapseProgress: () -> Float = { 0f },
  titleType: LabelType = LabelType.Display3,
) {
  Column {
    eyebrow?.let {
      Label(
        modifier = Modifier
          .padding(top = FormScreenLargeTitleTopSpacing)
          .graphicsLayer { alpha = formScreenExpandedTitleAlpha(collapseProgress()) },
        text = it,
        type = LabelType.Body2Mono
      )
    }
    title?.let {
      Label(
        modifier = Modifier
          .padding(top = if (eyebrow != null) FormScreenEyebrowToTitleSpacing else FormScreenLargeTitleTopSpacing)
          .graphicsLayer { alpha = formScreenExpandedTitleAlpha(collapseProgress()) },
        text = it,
        type = titleType
      )
    }
  }
}

private fun formScreenExpandedTitleAlpha(collapseProgress: Float): Float =
  (1f - collapseProgress).coerceIn(0f, 1f)

/**
 * Whether this content is in a two-pane form with a large title on the left. The right pane's
 * content lines up with the top of that title.
 */
@Suppress("CompositionLocalAllowlist")
internal val LocalIsBesideLargeTitle = compositionLocalOf { false }

private fun isBesideLargeTitle(
  formLayout: FormLayout,
  hasStartTitle: Boolean,
) = formLayout == FormLayout.TwoColumns && hasStartTitle

private val FormScreenLargeTitleTopSpacing = 24.dp
private val FormScreenEyebrowToTitleSpacing = 8.dp
private val FormScreenBottomContentPadding = 24.dp
