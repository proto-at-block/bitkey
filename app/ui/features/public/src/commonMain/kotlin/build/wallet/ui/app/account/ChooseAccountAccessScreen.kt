package build.wallet.ui.app.account

import build.wallet.ui.components.layout.bottomBar
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import bitkey.ui.framework_public.generated.resources.*
import build.wallet.statemachine.account.ChooseAccountAccessModel
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.button.buttonStyle
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.label.buildAnnotatedString
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.video.VideoPlayer
import build.wallet.ui.components.video.VideoScalingMode
import build.wallet.ui.compose.resId
import build.wallet.ui.model.button.ButtonModel.Size
import build.wallet.ui.model.button.ButtonModel.Treatment.*
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import org.jetbrains.compose.resources.painterResource

@Composable
fun ChooseAccountAccessScreen(
  modifier: Modifier = Modifier,
  model: ChooseAccountAccessModel,
) {
  val backgroundColor = Color.Black
  val contentTint = WalletTheme.colors.bitkeyGetStartedTint
  val subtitleTint = contentTint.copy(alpha = 0.72f)
  val legalNoticeText = model.legalNotice.buildAnnotatedString()

  BoxWithConstraints(
    modifier = modifier
      .fillMaxSize()
      .background(backgroundColor)
  ) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      // Video edge to edge across both halves, and under a side status bar, with the logo and
      // actions over it on the right.
      VideoPlayer(
        modifier = Modifier.matchParentSize(),
        resourcePath = chooseAccountAccessHeroVideoResource(wide = true),
        isLooping = true,
        backgroundColor = backgroundColor,
        scalingMode = VideoScalingMode.CROP
      )
      TwoPaneRow(
        // The video runs under a side status bar (see StatusBarGutter), so the logo and actions
        // keep clear of it themselves.
        modifier = Modifier
          .zIndex(1f)
          .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        start = {},
        end = {
          Column(modifier = Modifier.fillMaxSize()) {
            ChooseAccountAccessLogo(
              modifier = Modifier.windowInsetsPadding(
                WindowInsets.systemBars.only(WindowInsetsSides.Top)
              ),
              onClick = model.onLogoClick,
              contentTint = contentTint
            )
            Spacer(modifier = Modifier.weight(1f))
            ChooseAccountAccessFooter(
              model = model,
              legalNoticeText = legalNoticeText,
              backgroundColor = backgroundColor,
              contentTint = contentTint,
              subtitleTint = subtitleTint,
              horizontalPadding = 0.dp,
              bottomPadding = AdaptiveLayout.FooterBottomPadding
            )
          }
        }
      )
      return@BoxWithConstraints
    }

    VideoPlayer(
      modifier = Modifier.matchParentSize(),
      resourcePath = chooseAccountAccessHeroVideoResource(),
      isLooping = true,
      backgroundColor = backgroundColor,
      scalingMode = VideoScalingMode.CROP
    )

    Column(
      modifier = Modifier
        .fillMaxSize()
        .zIndex(1f)
        // The video runs under a side status bar (the folded iPhone Duo), while the logo and
        // actions center in the space beside it.
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
    ) {
      ChooseAccountAccessLogo(
        modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top)),
        onClick = model.onLogoClick,
        contentTint = contentTint
      )

      Spacer(modifier = Modifier.weight(1f))

      ChooseAccountAccessFooter(
        model = model,
        legalNoticeText = legalNoticeText,
        backgroundColor = backgroundColor,
        contentTint = contentTint,
        subtitleTint = subtitleTint
      )
    }
  }
}

@Composable
private fun ChooseAccountAccessLogo(
  modifier: Modifier = Modifier,
  onClick: () -> Unit,
  contentTint: Color,
) {
  Box(
    modifier = modifier.fillMaxWidth()
  ) {
    Image(
      modifier = Modifier
        .resId("logo")
        .align(Alignment.TopCenter)
        .padding(top = 40.dp)
        .size(48.dp)
        .clickable(
          indication = null,
          interactionSource = remember { MutableInteractionSource() },
          onClick = onClick
        ),
      painter = painterResource(Res.drawable.bitkey_icon_mark),
      contentDescription = "Bitkey Icon Mark",
      colorFilter = ColorFilter.tint(contentTint)
    )
  }
}

@Composable
private fun ChooseAccountAccessFooter(
  model: ChooseAccountAccessModel,
  legalNoticeText: AnnotatedString,
  backgroundColor: Color,
  contentTint: Color,
  subtitleTint: Color,
  horizontalPadding: Dp = 20.dp,
  bottomPadding: Dp = 20.dp,
) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(bottom = bottomPadding)
      .padding(horizontal = horizontalPadding)
      .windowInsetsPadding(WindowInsets.bottomBar),
    verticalArrangement = Arrangement.Bottom
  ) {
    val setUpWalletBaseStyle = WalletTheme.buttonStyle(
      treatment = Primary,
      size = Size.Footer
    )
    val setUpWalletButtonStyle = setUpWalletBaseStyle.copy(
      backgroundColor = contentTint,
      textStyle = setUpWalletBaseStyle.textStyle.copy(
        color = backgroundColor
      ),
      iconColor = backgroundColor
    )
    Button(
      text = "Set up a new wallet",
      style = setUpWalletButtonStyle,
      onClick = { model.buttons.first().onClick() }
    )
    Spacer(modifier = Modifier.height(16.dp))
    val moreOptionsBaseStyle = WalletTheme.buttonStyle(
      treatment = Secondary,
      size = Size.Footer
    )
    val moreOptionsButtonStyle = moreOptionsBaseStyle.copy(
      backgroundColor = contentTint.copy(alpha = 0.12f),
      textStyle = moreOptionsBaseStyle.textStyle.copy(color = contentTint),
      iconColor = contentTint
    )
    Button(
      text = "More options",
      style = moreOptionsButtonStyle,
      onClick = { model.buttons.last().onClick() }
    )
    Spacer(modifier = Modifier.height(16.dp))
    Label(
      text = legalNoticeText,
      type = LabelType.Body4Mono,
      alignment = TextAlign.Center,
      treatment = LabelTreatment.Unspecified,
      color = subtitleTint
    )
  }
}
