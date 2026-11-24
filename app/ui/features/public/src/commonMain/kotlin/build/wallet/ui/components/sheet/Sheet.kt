package build.wallet.ui.components.sheet

import build.wallet.ui.components.layout.bottomBar
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SheetState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.statemachine.core.SheetDragHandleTreatment
import build.wallet.statemachine.core.SheetModel
import build.wallet.statemachine.core.SheetSize
import build.wallet.statemachine.core.SheetSize.MIN40
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.layoutWidthClassFor
import build.wallet.ui.compose.getScreenSize
import build.wallet.ui.compose.thenIf
import build.wallet.ui.model.render
import build.wallet.ui.theme.WalletTheme
import kotlinx.coroutines.launch
import androidx.compose.material3.ModalBottomSheet as MaterialBottomSheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(
  modifier: Modifier = Modifier,
  model: SheetModel,
  sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
) {
  Sheet(
    modifier = modifier,
    dragHandleTreatment = model.dragHandleTreatment,
    size = model.size,
    sheetState = sheetState,
    onClosed = model.onClosed,
    content = {
      model.body.render()
    }
  )
}

@Composable
fun Sheet(
  modifier: Modifier = Modifier,
  dragHandleTreatment: SheetDragHandleTreatment = SheetDragHandleTreatment.STANDARD,
  size: SheetSize = SheetSize.DEFAULT,
  sheetState: SheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
  onClosed: () -> Unit,
  content: @Composable () -> Unit,
) {
  CompositionLocalProvider(
    LocalSheetCloser provides { sheetState.hide() }
  ) {
    SheetLayout(
      modifier = modifier,
      containerColor = WalletTheme.colors.background,
      dragHandleTreatment = dragHandleTreatment,
      size = size,
      onClosed = onClosed,
      sheetState = sheetState,
      sheetContent = content
    )
  }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
private fun SheetLayout(
  modifier: Modifier = Modifier,
  containerColor: Color = WalletTheme.colors.background,
  dragHandleTreatment: SheetDragHandleTreatment,
  size: SheetSize,
  sheetState: SheetState,
  onClosed: () -> Unit,
  sheetContent: @Composable () -> Unit,
) {
  // A sheet has no meaningful parent constraint, so its width class comes from the window. On
  // expanded windows it covers the right half rather than spanning the full width.
  val isExpanded = layoutWidthClassFor(getScreenSize().width) == LayoutWidthClass.Expanded
  val endPanePlacement = if (isExpanded) sheetEndPanePlacement() else null

  // Scope used to request showing and hiding the sheet.
  val coroutineScope = rememberStableCoroutineScope()

  val sheetShape = RoundedCornerShape(
    topStart = SheetCornerRadius,
    topEnd = SheetCornerRadius
  )

  // Expanded windows have no status bar above the sheet to hold it down, so it keeps the screen
  // margin above it instead of reaching the top edge. Material sizes the sheet to its content
  // and opens it to that height, so the cap goes on the content, less the drag handle and bottom
  // inset that Material adds around it.
  val density = LocalDensity.current
  val bottomInset = with(density) { WindowInsets.bottomBar.getBottom(density).toDp() }
  val contentMaxHeight = getScreenSize().height - AdaptiveLayout.OuterPadding - bottomInset -
    if (dragHandleTreatment == SheetDragHandleTreatment.STANDARD) StandardDragHandleHeight else 0.dp

  MaterialBottomSheet(
    containerColor = containerColor,
    onDismissRequest = {
      coroutineScope.launch {
        if (sheetState.isVisible) {
          sheetState.hide()
        }
        onClosed()
      }
    },
    modifier = modifier
      // Filling the width ahead of Material's own `widthIn(max = sheetMaxWidth)` overrides that cap,
      // so only fill on compact windows, where the sheet has always spanned the full width.
      .thenIf(!isExpanded) { Modifier.fillMaxWidth() }
      .then(endPanePlacement?.let { Modifier.offset(x = it.offsetFromCenter) } ?: Modifier)
      .thenIf(size == MIN40) {
        modifier.heightIn(min = getScreenSize().height * 0.4f)
      },
    sheetState = sheetState,
    shape = sheetShape,
    dragHandle = if (dragHandleTreatment == SheetDragHandleTreatment.STANDARD) {
      {
        DragHandle(
          Modifier.padding(top = DragHandleTopPadding, bottom = StandardDragHandleBottomPadding)
        )
      }
    } else {
      null
    },
    tonalElevation = sheetElevation,
    sheetMaxWidth = endPanePlacement?.width ?: BottomSheetDefaults.SheetMaxWidth,
    content = {
      Box(
        modifier = Modifier
          .thenIf(isExpanded) { Modifier.heightIn(max = contentMaxHeight) }
          .thenIf(dragHandleTreatment == SheetDragHandleTreatment.OVERLAY) {
            Modifier.clip(sheetShape)
          }
          .animateContentSize(
            alignment = Alignment.Center,
            animationSpec = spring(
              stiffness = Spring.StiffnessMedium,
              visibilityThreshold = IntSize.VisibilityThreshold
            )
          )
      ) {
        Column {
          sheetContent()
        }

        if (dragHandleTreatment == SheetDragHandleTreatment.OVERLAY) {
          DragHandle(
            modifier = Modifier
              .align(Alignment.TopCenter)
              .padding(top = DragHandleTopPadding)
          )
        }
      }
    },
    scrimColor = WalletTheme.colors.mask,
    contentWindowInsets = { WindowInsets.bottomBar }
  )
}

internal val SheetCornerRadius = 32.dp
private val sheetElevation = 24.dp
private val DragHandleTopPadding = 12.dp
private val DragHandleHeight = 4.dp
private val StandardDragHandleBottomPadding = 16.dp

/** Height a [SheetDragHandleTreatment.STANDARD] drag handle adds above the sheet's content. */
private val StandardDragHandleHeight =
  DragHandleTopPadding + DragHandleHeight + StandardDragHandleBottomPadding

/**
 * Material's drag handle uses different colors, handle shape and padding, so we implement our own.
 */
@Composable
private fun DragHandle(modifier: Modifier = Modifier) {
  Box(
    modifier
      .background(
        color = WalletTheme.colors.foreground30,
        shape = RoundedCornerShape(32.dp)
      )
      .height(DragHandleHeight)
      .width(32.dp)
  )
}

/** Where a sheet sits over the right half: its width, and its shift from the window's center. */
private class SheetEndPanePlacement(
  val offsetFromCenter: Dp,
  val width: Dp,
)

/**
 * Material centers the sheet in the window, so this measures the right half of the window, from
 * the fold to the right edge, and how far its center is from the window's. The sheet runs edge to
 * edge there, ignoring the pane margins, but stays clear of a side status bar on the right.
 */
@Composable
private fun sheetEndPanePlacement(): SheetEndPanePlacement {
  val windowWidth = getScreenSize().width
  val density = LocalDensity.current
  // The app pins LTR, so the right half is the end side.
  val rightInset = with(density) {
    WindowInsets.safeDrawing.getRight(density, LayoutDirection.Ltr).toDp()
  }
  val left = windowWidth / 2
  val right = windowWidth - rightInset
  return SheetEndPanePlacement(
    offsetFromCenter = (left + right) / 2 - windowWidth / 2,
    width = right - left
  )
}
