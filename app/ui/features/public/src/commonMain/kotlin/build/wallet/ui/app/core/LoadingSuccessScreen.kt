package build.wallet.ui.app.core

import androidx.compose.foundation.layout.union
import androidx.compose.runtime.NonRestartableComposable
import build.wallet.ui.components.layout.bottomBar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.LoadingSuccessBodyModel.State.Success
import build.wallet.ui.app.core.form.FormScreen
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.loading.DesignSystemDotIndicator
import build.wallet.ui.components.loading.rememberShuffledDotLoadingIcon
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType

@Composable
fun LoadingSuccessScreen(
  modifier: Modifier = Modifier,
  model: LoadingSuccessBodyModel,
) {
  BoxWithConstraints(modifier = modifier.fillMaxSize()) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      LoadingSuccessTwoPane(model = model)
    } else {
      LoadingSuccessSingleColumn(model = model)
    }
  }
}

@Composable
private fun LoadingSuccessSingleColumn(model: LoadingSuccessBodyModel) {
  FormScreen(
    modifier = Modifier.fillMaxSize(),
    onBack = null,
    headerToMainContentSpacing = 0,
    headerContent = null,
    mainContent = {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .weight(1f),
        contentAlignment = Alignment.Center
      ) {
        LoadingSuccessContent(model = model)
      }
    },
    footerContent = {
      LoadingSuccessButtons(model = model)
    }
  )
}

/**
 * Expanded-window version: the loading (or success) visual centered in the left pane, and the
 * message centered in the right pane, with any buttons at the bottom of the right pane.
 */
@Composable
private fun LoadingSuccessTwoPane(model: LoadingSuccessBodyModel) {
  TwoPaneRow(
    modifier = Modifier
      .fillMaxSize()
      .background(WalletTheme.colors.background)
      // Vertical only: the side status bar inset is already applied by StatusBarGutter, and padding
      // it again here narrows the panes and pulls them off the fold.
      .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top).union(WindowInsets.bottomBar)),
    start = {
      Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        LoadingSuccessAsset(state = model.state)
      }
    },
    end = {
      BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val paneHeight = constraints.maxHeight
        Column(modifier = Modifier.fillMaxSize()) {
          CenteredInPaneAboveButtons(
            paneHeight = paneHeight,
            modifier = Modifier.weight(1f).fillMaxWidth()
          ) {
            LoadingSuccessText(model = model)
          }
          if (model.primaryButton != null || model.secondaryButton != null) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = AdaptiveLayout.FooterBottomPadding)
            ) {
              LoadingSuccessButtons(model = model)
            }
          }
        }
      }
    }
  )
}

/**
 * Centers [content] in the full pane height, like the asset in the other pane, so the two line up
 * across the fold. Text too tall to stay centered moves up so it stays clear of the buttons below,
 * and scrolls if it still doesn't fit.
 */
@Composable
private fun CenteredInPaneAboveButtons(
  paneHeight: Int,
  modifier: Modifier = Modifier,
  content: @Composable () -> Unit,
) {
  BoxWithConstraints(modifier = modifier) {
    val areaHeight = constraints.maxHeight
    Layout(
      content = content,
      modifier = Modifier
        .fillMaxWidth()
        .verticalScroll(rememberScrollState())
    ) { measurables, scrollConstraints ->
      val placeable = measurables.single().measure(scrollConstraints.copy(minWidth = 0, minHeight = 0))
      val width = scrollConstraints.maxWidth
      val centered = Alignment.Center.align(
        size = IntSize(placeable.width, placeable.height),
        space = IntSize(width, paneHeight),
        layoutDirection = layoutDirection
      )
      val top = centered.y.coerceAtMost(areaHeight - placeable.height).coerceAtLeast(0)
      layout(width, top + placeable.height) {
        placeable.place(centered.x, top)
      }
    }
  }
}

@Composable
private fun LoadingSuccessButtons(model: LoadingSuccessBodyModel) {
  val buttons = listOfNotNull(
    model.secondaryButton,
    model.primaryButton
  )
  if (buttons.isNotEmpty()) {
    Column {
      buttons.forEach { buttonModel ->
        if (buttonModel != buttons.first()) {
          Spacer(modifier = Modifier.height(16.dp))
        }
        Button(model = buttonModel)
      }
    }
  }
}

@Composable
private fun LoadingSuccessContent(
  model: LoadingSuccessBodyModel,
) {
  Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    LoadingSuccessAsset(state = model.state)

    Spacer(modifier = Modifier.height(20.dp))

    LoadingSuccessText(model = model)
  }
}

@Composable
private fun LoadingSuccessText(model: LoadingSuccessBodyModel) {
  Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    // Always show the label regardless of if there's a message or not so that
    // the loading and success states line up
    Label(
      text = model.message ?: " ",
      type = LabelType.Body3Mono,
      alignment = TextAlign.Center
    )

    model.description?.let { description ->
      Spacer(modifier = Modifier.height(16.dp))
      Label(
        text = description,
        type = LabelType.Body2Regular,
        alignment = TextAlign.Center
      )
    }
  }
}

@Composable
@NonRestartableComposable
private fun LoadingSuccessAsset(
  state: LoadingSuccessBodyModel.State,
) {
  DesignSystemDotAsset(state = state)
}

@Composable
private fun DesignSystemDotAsset(state: LoadingSuccessBodyModel.State) {
  val loadingIcon = rememberShuffledDotLoadingIcon(enabled = state !is Success)
  val icon = if (state is Success) Icon.DotVerification else loadingIcon

  DesignSystemDotIndicator(
    modifier = Modifier.size(80.dp),
    icon = icon
  )
}
