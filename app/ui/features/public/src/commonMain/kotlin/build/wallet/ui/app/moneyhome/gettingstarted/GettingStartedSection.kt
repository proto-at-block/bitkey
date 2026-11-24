package build.wallet.ui.app.moneyhome.gettingstarted

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.moneyhome.card.gettingstarted.GettingStartedSectionModel
import build.wallet.statemachine.moneyhome.card.gettingstarted.GettingStartedTileModel
import build.wallet.ui.components.icon.IconImage
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.list.ListHeader
import build.wallet.ui.compose.thenIf
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.icon.IconTint
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType

private const val GETTING_STARTED_TILE_ASPECT_RATIO = 168f / 116f
private const val GETTING_STARTED_TILE_CHEVRON_SIZE_DP = 16
private val GETTING_STARTED_TILE_PEEK_WIDTH = 36.dp

/**
 * @param startBleed how much of the section's width at its start the tiles scroll through, rather
 * than being kept clear of, such as the screen's margin.
 * @param endBleed the same at its end. Scrolling stops with the last tile lined up with the rest
 * of the section.
 * @param shadesEnd whether the end edge casts a soft shadow over the tiles while more of them are
 * past it, so they look like they scroll under a side status bar there (the iPhone Duo).
 *
 * The header and tile sizes keep to the rest of the section.
 */
@Composable
fun GettingStartedSection(
  modifier: Modifier = Modifier,
  model: GettingStartedSectionModel,
  startBleed: Dp = 0.dp,
  endBleed: Dp = 0.dp,
  shadesEnd: Boolean = false,
) {
  val sortedTiles = remember(model.incomplete, model.complete) {
    model.incomplete + model.complete
  }

  Column(modifier = modifier.fillMaxWidth()) {
    ListHeader(
      modifier = Modifier.padding(start = startBleed, end = endBleed),
      title = model.title,
      titleType = LabelType.Body3Mono
    )

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
      val tileSpacing = 10.dp
      val sectionWidth = maxWidth - startBleed - endBleed
      val tileWidth = if (sortedTiles.size > 2) {
        (sectionWidth - tileSpacing - GETTING_STARTED_TILE_PEEK_WIDTH) / 2
      } else {
        (sectionWidth - tileSpacing) / 2
      }

      val scrollState = rememberScrollState()
      val endShadowAlpha by animateFloatAsState(
        targetValue = if (shadesEnd && scrollState.canScrollForward) 1f else 0f,
        label = "GettingStartedEndShadow"
      )
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .thenIf(shadesEnd) { Modifier.endEdgeShadow(alpha = { endShadowAlpha }) }
          .horizontalScroll(scrollState)
          .padding(start = startBleed, end = endBleed),
        horizontalArrangement = Arrangement.spacedBy(tileSpacing)
      ) {
        sortedTiles.forEach { tile ->
          key(tile.id) {
            GettingStartedTile(
              task = tile,
              tileWidth = tileWidth
            )
          }
        }
      }
    }
  }
}

/** A shadow cast inward from the end edge, over the content, at [alpha]. */
private fun Modifier.endEdgeShadow(alpha: () -> Float): Modifier =
  drawWithContent {
    drawContent()
    val shadowAlpha = alpha()
    if (shadowAlpha == 0f) return@drawWithContent
    val width = END_EDGE_SHADOW_WIDTH.toPx()
    val endX = if (layoutDirection == LayoutDirection.Ltr) size.width else 0f
    val startX = if (layoutDirection == LayoutDirection.Ltr) endX - width else width
    drawRect(
      brush = Brush.horizontalGradient(
        colors = listOf(Color.Transparent, Color.Black.copy(alpha = END_EDGE_SHADOW_OPACITY)),
        startX = startX,
        endX = endX
      ),
      topLeft = Offset(minOf(startX, endX), 0f),
      size = Size(width, size.height),
      alpha = shadowAlpha
    )
  }

private val END_EDGE_SHADOW_WIDTH = 8.dp
private const val END_EDGE_SHADOW_OPACITY = 0.12f

@Composable
private fun GettingStartedTile(
  task: GettingStartedTileModel,
  tileWidth: Dp,
) {
  val interactionSource = remember { MutableInteractionSource() }
  val isClickable = task.onClick != null
  val cornerRadius = 8.dp

  Box(
    modifier = Modifier
      .width(tileWidth)
      .aspectRatio(GETTING_STARTED_TILE_ASPECT_RATIO)
      .thenIf(isClickable) {
        Modifier.clickable(
          interactionSource = interactionSource,
          indication = null,
          onClick = { task.onClick?.invoke() }
        )
      }
      .background(
        color = WalletTheme.colors.secondary,
        shape = RoundedCornerShape(cornerRadius)
      )
      .thenIf(task.isComplete) { Modifier.alpha(0.3f) }
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      task.leadingIcon?.let {
        IconImage(model = it)
      }

      if (!task.isComplete) {
        IconImage(
          modifier = Modifier.thenIf(!task.isEnabled) { Modifier.alpha(0.3f) },
          model = IconModel(
            icon = Icon.CaretRight,
            iconSize = IconSize.Custom(GETTING_STARTED_TILE_CHEVRON_SIZE_DP),
            iconTint = IconTint.On30
          )
        )
      }
    }

    Label(
      modifier = Modifier
        .align(Alignment.BottomStart)
        .padding(12.dp),
      text = task.title,
      type = LabelType.Body2Regular,
      treatment =
        when {
          task.isComplete -> LabelTreatment.Secondary
          task.isEnabled -> LabelTreatment.Primary
          else -> LabelTreatment.Disabled
        }
    )
  }
}
