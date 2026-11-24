@file:Suppress("TooManyFunctions")

package build.wallet.ui.components.button

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.statemachine.core.Icon
import build.wallet.ui.components.icon.Icon
import build.wallet.ui.components.loading.LoadingBadge
import build.wallet.ui.components.screen.fadeThroughEnter
import build.wallet.ui.components.screen.fadeThroughExit
import build.wallet.ui.components.screen.fadeThroughSizeSpec
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.sheet.LocalSheetCloser
import build.wallet.ui.compose.buttonTestTag
import build.wallet.ui.compose.resId
import build.wallet.ui.compose.scalingClickable
import build.wallet.ui.compose.thenIf
import build.wallet.ui.model.Click
import build.wallet.ui.model.SheetClosingClick
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Size
import build.wallet.ui.model.button.ButtonModel.Size.Regular
import build.wallet.ui.model.button.ButtonModel.Treatment
import build.wallet.ui.model.button.ButtonModel.Treatment.Primary
import build.wallet.ui.theme.WalletTheme
import kotlinx.coroutines.launch

@Composable
fun Button(
  model: ButtonModel,
  modifier: Modifier = Modifier,
) {
  with(model) {
    Button(
      text = text,
      modifier = modifier,
      enabled = isEnabled,
      isLoading = isLoading,
      leadingIcon = leadingIcon,
      treatment = treatment,
      size = size,
      onClick = model.onClick,
      animateContentChanges = animateContentChanges
    )
  }
}

/**
 * @param isLoading - if `true`, button's content (text and leading icon) will be hidden, and a
 * loading indicator will be shown, without changing button's size (based on otherwise shown content).
 * When [isLoading] is `true`, the [onClick] is disabled. [isLoading] is useful for showing some
 * loading state if clicking the button results in an async operation.
 * @param animateContentChanges - if `true`, a change to [text] or [leadingIcon] crossfades and the
 * button resizes smoothly to fit, instead of changing at once.
 */
@Composable
fun Button(
  text: String,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  isLoading: Boolean = false,
  leadingIcon: Icon? = null,
  treatment: Treatment = Primary,
  size: Size = Regular,
  onClick: Click,
  animateContentChanges: Boolean = false,
) {
  // when the onClick is of type [Click.SheetClosingClick], we need to close the sheet first and then
  // invoke the onClick callback.
  // Otherwise, we can just invoke the onClick callback.
  val clickHandler: () -> Unit =
    when (onClick) {
      is SheetClosingClick -> {
        val scope = rememberStableCoroutineScope()
        val sheetCloser = LocalSheetCloser.current
        {
          scope.launch {
            sheetCloser()
          }.invokeOnCompletion { onClick() }
        }
      }

      is StandardClick -> onClick::invoke
    }

  Button(
    text = text,
    modifier = modifier,
    enabled = enabled,
    isLoading = isLoading,
    leadingIcon = leadingIcon,
    style =
      WalletTheme.buttonStyle(
        treatment = treatment,
        size = size,
        enabled = enabled
      ),
    onClick = clickHandler,
    animateContentChanges = animateContentChanges
  )
}

@Composable
fun Button(
  text: String,
  style: ButtonStyle,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  leadingIcon: Icon? = null,
  isLoading: Boolean = false,
  enabled: Boolean = true,
  animateContentChanges: Boolean = false,
) {
  val textToRender = if (style.isAllCaps) text.uppercase() else text

  Button(
    modifier = modifier,
    enabled = enabled,
    isLoading = isLoading,
    style = style,
    resolvedTestTag = buttonTestTag(text),
    onClick = onClick
  ) {
    if (animateContentChanges) {
      // Keyed on what's drawn, so a new click handler alone doesn't crossfade.
      AnimatedContent(
        targetState = ButtonContentModel(text = textToRender, leadingIcon = leadingIcon),
        transitionSpec = {
          fadeThroughEnter() togetherWith fadeThroughExit() using
            SizeTransform(clip = false) { _, _ -> fadeThroughSizeSpec() }
        },
        contentAlignment = Alignment.Center,
        label = "button-content"
      ) { content ->
        ButtonContent(content = content, style = style, enabled = enabled)
      }
    } else {
      ButtonContent(
        content = ButtonContentModel(text = textToRender, leadingIcon = leadingIcon),
        style = style,
        enabled = enabled
      )
    }
  }
}

private data class ButtonContentModel(
  val text: String,
  val leadingIcon: Icon?,
)

@Composable
private fun ButtonContent(
  content: ButtonContentModel,
  style: ButtonStyle,
  enabled: Boolean,
) {
  val disabledContentAlpha = 0.3f
  Row(verticalAlignment = Alignment.CenterVertically) {
    content.leadingIcon?.let {
      Icon(
        icon = it,
        size = style.iconSize,
        color = style.iconColor,
        modifier = if (enabled) Modifier else Modifier.alpha(disabledContentAlpha)
      )
      if (content.text.isNotBlank()) Spacer(modifier = Modifier.width(style.iconGap))
    }
    Label(
      text = content.text,
      style = style.textStyle,
      modifier = if (enabled) Modifier else Modifier.alpha(disabledContentAlpha)
    )
  }
}

@Composable
internal fun Button(
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  isLoading: Boolean = false,
  style: ButtonStyle,
  resolvedTestTag: String,
  onClick: () -> Unit,
  content: @Composable () -> Unit,
) {
  Box(
    modifier =
      modifier
        .resId(resolvedTestTag)
        .run {
          style.height?.let { height(it) } ?: this
        }
        .defaultMinSize(minWidth = style.minWidth)
        .thenIf(style.fillWidth) {
          Modifier.fillMaxWidth()
        }
        .scalingClickable(
          enabled = enabled && !isLoading,
          onClick = onClick
        )
        // Only clip buttons that draw a background. Clipping backgroundless buttons to the pill
        // shape crops the leading/trailing characters of long labels that fill the button width.
        .thenIf(style.hasBackground) {
          Modifier
            .clip(style.shape)
            .background(
              color = style.backgroundColor,
              shape = style.shape
            )
        },
    contentAlignment = Alignment.Center
  ) {
    Box(
      modifier =
        Modifier
          .defaultMinSize(minHeight = 48.dp)
          .padding(
            vertical = style.verticalPadding,
            horizontal = style.horizontalPadding
          ),
      contentAlignment = Alignment.Center
    ) {
      AnimatedVisibility(
        visible = isLoading,
        enter = fadeIn(),
        exit = fadeOut()
      ) {
        LoadingBadge(
          modifier = Modifier.size(24.dp),
          color = style.iconColor
        )
      }

      AnimatedVisibility(
        visible = !isLoading,
        enter = fadeIn(),
        exit = fadeOut()
      ) {
        content()
      }
    }
  }
}
