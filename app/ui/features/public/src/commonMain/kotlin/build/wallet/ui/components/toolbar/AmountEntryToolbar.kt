package build.wallet.ui.components.toolbar

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Alignment.Companion.CenterHorizontally
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment.Secondary
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.model.toolbar.inlineTitle
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType

@Composable
@ReadOnlyComposable
internal fun amountEntryBackgroundColor(): Color =
  WalletTheme.colors.subtleBackground

// Modifier intentionally targets the toolbar content row inside the chrome.
@Suppress("ModifierNotUsedAtRoot")
@Composable
internal fun AmountEntryToolbar(
  model: ToolbarModel,
  modifier: Modifier = Modifier,
) {
  val backgroundColor = amountEntryBackgroundColor()
  val topPadding = collapsibleToolbarTopPadding()

  Column(
    modifier = Modifier
      .fillMaxWidth()
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .defaultMinSize(
          minHeight = topPadding +
            AmountEntryToolbarHeight +
            AmountEntryToolbarBottomPadding
        )
        .background(backgroundColor)
    ) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .padding(
            top = topPadding,
            bottom = AmountEntryToolbarBottomPadding
          )
      ) {
        AmountEntryToolbarContent(
          modifier = modifier,
          model = model
        )
      }
    }
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(AmountEntryToolbarBottomGradientHeight)
        .background(
          brush =
            Brush.verticalGradient(
              colors =
                listOf(
                  backgroundColor,
                  backgroundColor.copy(alpha = 0.65f),
                  Color.Transparent
                )
            )
        )
    )
  }
}

@Composable
private fun AmountEntryToolbarContent(
  modifier: Modifier = Modifier,
  model: ToolbarModel,
) {
  val inVerticalBar = showToolbarInVerticalBar(model)
  Box(
    modifier = modifier
      .fillMaxWidth()
      .defaultMinSize(minHeight = AmountEntryToolbarHeight)
  ) {
    Box(modifier = Modifier.align(Alignment.CenterStart)) {
      model.leadingAccessory?.let {
        ToolbarAccessory(it, toolbarInVerticalBar = inVerticalBar)
      }
    }
    Box(modifier = Modifier.align(Alignment.Center)) {
      AmountEntryToolbarMiddleContent(model = model)
    }
    Box(modifier = Modifier.align(Alignment.CenterEnd)) {
      model.trailingAccessory?.let {
        ToolbarAccessory(it, toolbarInVerticalBar = inVerticalBar)
      }
    }
  }
}

@Composable
internal fun AmountEntryToolbarMiddleContent(
  model: ToolbarModel,
) {
  model.inlineTitle?.let { inline ->
    Column(horizontalAlignment = CenterHorizontally) {
      Label(
        text = inline.title,
        type = LabelType.Body2Regular
      )
      inline.subtitle?.let {
        Label(
          text = it,
          type = LabelType.Body3Regular,
          treatment = Secondary
        )
      }
    }
  }
}

internal val AmountEntryToolbarHeight = 48.dp
private val AmountEntryToolbarBottomPadding = 8.dp
private val AmountEntryToolbarBottomGradientHeight = 20.dp
