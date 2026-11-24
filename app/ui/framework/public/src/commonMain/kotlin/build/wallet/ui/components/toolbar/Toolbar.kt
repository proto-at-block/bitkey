@file:Suppress("TooManyFunctions")

package build.wallet.ui.components.toolbar

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toIntSize
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.icon.IconButton
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment.Secondary
import build.wallet.ui.compose.getScreenSize
import build.wallet.ui.compose.thenIf
import build.wallet.ui.compose.thenIfNotNull
import build.wallet.ui.model.icon.IconBackgroundType
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.ButtonAccessory
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.model.toolbar.ToolbarTitleModel
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.imageResource

@Composable
fun Toolbar(
  model: ToolbarModel,
  modifier: Modifier = Modifier,
  showDesignSystemChrome: Boolean = true,
  designSystemChromeBackgroundColor: Color = WalletTheme.colors.background,
  showDesignSystemBottomGradient: Boolean = true,
) {
  val inVerticalBar = showToolbarInVerticalBar(model)
  Toolbar(
    modifier = modifier,
    showDesignSystemChrome = showDesignSystemChrome,
    designSystemChromeBackgroundColor = designSystemChromeBackgroundColor,
    showDesignSystemBottomGradient = showDesignSystemBottomGradient,
    showsRow = !toolbarRowInVerticalBar(model),
    leadingContent = {
      model.leadingAccessory?.let {
        ToolbarAccessory(it, toolbarInVerticalBar = inVerticalBar)
      }
    },
    middleContent = {
      when (val title = model.title) {
        is ToolbarTitleModel.Inline -> {
          Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Label(text = title.title, type = LabelType.Title2)
            title.subtitle?.let {
              Label(text = it, type = LabelType.Title3, treatment = Secondary)
            }
          }
        }
        // Large titles are rendered by the host screen (e.g. FormScreen's large-title layout),
        // not inline by the toolbar row itself.
        is ToolbarTitleModel.Large -> Unit
        null -> Unit
      }
    },
    trailingContent = {
      model.trailingAccessory?.let {
        ToolbarAccessory(it, toolbarInVerticalBar = inVerticalBar)
      }
    }
  )
}

/**
 * Draws [model], unless [toolbarInVerticalBar] (from [showToolbarInVerticalBar]) says the vertical
 * bar shows it instead.
 */
@Composable
fun ToolbarAccessory(
  model: ToolbarAccessoryModel,
  toolbarInVerticalBar: Boolean = false,
) {
  if (toolbarInVerticalBar && model.verticalBarButton() != null) return
  when (model) {
    is ButtonAccessory -> Button(model.model)
    is IconAccessory -> {
      val iconBackgroundType = when (val bg = model.model.iconModel.iconBackgroundType) {
        is IconBackgroundType.Circle -> IconBackgroundType.Circle(
          circleSize = IconSize.Custom(44),
          color = bg.color
        )
        else -> bg
      }

      IconButton(
        model =
          model.model.copy(
            iconModel =
              model.model.iconModel.copy(
                iconBackgroundType = iconBackgroundType
              )
          )
      )
    }
  }
}

/**
 * Tool bar component that allows displaying arbitrary leading, middle, and/or
 * trailing contents as slots.
 *
 *  ```
 * ┌────────────────────────────────────────────┐
 * │ ┌────────────┐┌────────────┐┌────────────┐ │
 * │ │  leading   ││   middle   ││  trailing  │ │
 * │ └────────────┘└────────────┘└────────────┘ │
 * └────────────────────────────────────────────┘
 * ```
 *
 * Without [showsRow], the slots and the row's height are left out, keeping only the chrome's
 * padding, for a row with nothing to show (see [toolbarRowInVerticalBar]).
 */
// Modifier intentionally targets the toolbar content row inside the chrome.
@Suppress("ModifierNotUsedAtRoot")
@Composable
fun Toolbar(
  modifier: Modifier = Modifier,
  showDesignSystemChrome: Boolean = true,
  designSystemChromeBackgroundColor: Color = WalletTheme.colors.background,
  showDesignSystemBottomGradient: Boolean = true,
  showsRow: Boolean = true,
  leadingContent: @Composable (() -> Unit)? = null,
  middleContent: @Composable (() -> Unit)? = null,
  trailingContent: @Composable (() -> Unit)? = null,
  backgroundDrawable: DrawableResource? = null,
) {
  val screenSize = getScreenSize()
  val movableLeading = leadingContent?.let { remember(it) { movableContentOf(it) } }
  val movableMiddle = middleContent?.let { remember(it) { movableContentOf(it) } }
  val movableTrailing = trailingContent?.let { remember(it) { movableContentOf(it) } }

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .thenIfNotNull(backgroundDrawable) {
        val img = imageResource(it)
        val width = with(LocalDensity.current) { screenSize.width.toPx() }
        val scale = width / img.width
        val height = with(LocalDensity.current) { (img.height * scale).toDp() }

        drawBehind {
          val xOffset = (screenSize.width.toPx() - size.width) / 2
          drawImage(
            image = img,
            dstOffset = Offset(x = -xOffset, y = 0f).round(),
            dstSize = Size(width, height.toPx()).toIntSize()
          )
        }.heightIn(min = height)
      },
    contentAlignment = Alignment.TopCenter
  ) {
    if (showDesignSystemChrome) {
      val hasHeroImage = backgroundDrawable != null
      val topPadding = toolbarTopPadding()
      Column(
        modifier = Modifier
          .fillMaxWidth()
      ) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(
              minHeight = topPadding +
                (if (showsRow) ToolbarHeight else 0.dp) +
                ToolbarBottomPadding
            )
            .thenIf(!hasHeroImage) {
              Modifier.background(designSystemChromeBackgroundColor)
            }
        ) {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .padding(
                top = topPadding,
                bottom = ToolbarBottomPadding
              )
          ) {
            if (showsRow) {
              ToolbarContainer {
                Box(
                  modifier = modifier.fillMaxWidth()
                ) {
                  ToolbarSlotBox(modifier = Modifier.align(Alignment.CenterStart)) {
                    movableLeading?.invoke()
                  }
                  ToolbarSlotBox(modifier = Modifier.align(Alignment.Center)) {
                    movableMiddle?.invoke()
                  }
                  ToolbarSlotBox(modifier = Modifier.align(Alignment.CenterEnd)) {
                    movableTrailing?.invoke()
                  }
                }
              }
            }
          }
        }
        if (showDesignSystemBottomGradient && !hasHeroImage) {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(ToolbarBottomGradientHeight)
              .background(
                brush =
                  Brush.verticalGradient(
                    colors =
                      listOf(
                        designSystemChromeBackgroundColor,
                        designSystemChromeBackgroundColor.copy(alpha = 0.65f),
                        Color.Transparent
                      )
                  )
              )
          )
        }
      }
    } else if (showsRow) {
      ToolbarContainer {
        Box(
          modifier = modifier.fillMaxWidth()
        ) {
          ToolbarSlotBox(modifier = Modifier.align(Alignment.CenterStart)) {
            movableLeading?.invoke()
          }
          ToolbarSlotBox(modifier = Modifier.align(Alignment.Center)) {
            movableMiddle?.invoke()
          }
          ToolbarSlotBox(modifier = Modifier.align(Alignment.CenterEnd)) {
            movableTrailing?.invoke()
          }
        }
      }
    }
  }
}

@Composable
@NonRestartableComposable
fun EmptyToolbar(modifier: Modifier = Modifier) {
  Toolbar(modifier = modifier)
}

@Composable
private fun BoxScope.ToolbarSlotBox(
  modifier: Modifier = Modifier,
  content: @Composable BoxScope.() -> Unit,
) {
  Box(
    modifier = modifier,
    content = content
  )
}

/**
 * Slot-based container component for toolbar.
 */
@Composable
private fun ToolbarContainer(content: @Composable () -> Unit) {
  Box(
    modifier =
      Modifier
        .fillMaxWidth()
        .defaultMinSize(minHeight = ToolbarHeight),
    contentAlignment = Alignment.CenterStart
  ) {
    content()
  }
}

private val ToolbarHeight = 48.dp
private val ToolbarTopPadding = 24.dp
private val ToolbarBottomPadding = 8.dp
private val ToolbarBottomGradientHeight = 20.dp

/**
 * Top padding used when no status bar sits above the window and it's beside the app instead
 * (unfolded iPhone Duo in landscape). Matches the side and bottom margins there.
 */
private val ToolbarTopPaddingWithoutStatusBar = 32.dp

@Composable
private fun toolbarTopPadding(): Dp {
  val density = LocalDensity.current
  val layoutDirection = LocalLayoutDirection.current
  val hasTopInset = WindowInsets.statusBars.getTop(density) > 0
  val hasHorizontalInset =
    WindowInsets.safeDrawing.getLeft(density, layoutDirection) > 0 ||
      WindowInsets.safeDrawing.getRight(density, layoutDirection) > 0
  return if (!hasTopInset && hasHorizontalInset) ToolbarTopPaddingWithoutStatusBar else ToolbarTopPadding
}
