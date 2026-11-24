package build.wallet.ui.app.core.form

import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import bitkey.ui.framework_public.generated.resources.Res
import bitkey.ui.framework_public.generated.resources.beneficiary_onboarding_start
import bitkey.ui.framework_public.generated.resources.bitkey_gallery
import bitkey.ui.framework_public.generated.resources.how_inheritance_works
import build.wallet.statemachine.core.form.HeroFormBodyModel
import build.wallet.statemachine.core.form.HeroFormBodyModel.HeroContent
import build.wallet.ui.components.callout.Callout
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.TwoPaneContentWithFooter
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.toolbar.Toolbar
import build.wallet.ui.components.toolbar.collapsibleToolbarTopPadding
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.system.BackHandler
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import org.jetbrains.compose.resources.DrawableResource
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.painterResource

/**
 * Slot-based screen for [HeroFormBodyModel].
 *
 * Renders a large hero image at the top that scrolls away under a sticky toolbar
 * containing the leading accessory, followed by a headline/subline, an optional
 * callout, and a footer with primary / secondary buttons.
 */
@Composable
fun HeroFormScreen(
  model: HeroFormBodyModel,
  modifier: Modifier = Modifier,
) {
  BackHandler(onBack = model.onBack)

  val background = WalletTheme.colors.background
  val horizontalPadding = 20.dp
  val headerToMainContentSpacing = 16.dp
  val drawable = model.heroContent.drawable()
  // Hoisted above the layout branch so folding or unfolding the window keeps the scroll position.
  val scrollState = rememberScrollState()

  BoxWithConstraints(modifier = modifier.fillMaxSize()) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      HeroFormScreenTwoPane(
        model = model,
        drawable = drawable,
        background = background,
        headerToMainContentSpacing = headerToMainContentSpacing,
        scrollState = scrollState
      )
      return@BoxWithConstraints
    }

    HeroFormScreenCompact(
      model = model,
      drawable = drawable,
      background = background,
      horizontalPadding = horizontalPadding,
      headerToMainContentSpacing = headerToMainContentSpacing,
      scrollState = scrollState
    )
  }
}

@Composable
private fun HeroFormScreenCompact(
  model: HeroFormBodyModel,
  drawable: DrawableResource,
  background: Color,
  horizontalPadding: Dp,
  headerToMainContentSpacing: Dp,
  scrollState: ScrollState,
) {
  Column(
    modifier = Modifier
      .fillMaxSize()
      .background(background)
      .imePadding()
  ) {
    BoxWithConstraints(modifier = Modifier.weight(1f)) {
      val viewportHeight = maxHeight
      var heroImageHeightPx by remember { mutableIntStateOf(0) }
      val heroToolbarTopPadding = collapsibleToolbarTopPadding()
      val solidToolbarHeightPx = with(LocalDensity.current) {
        (heroToolbarTopPadding + HeroToolbarHeight + HeroToolbarBottomPadding).toPx()
      }
      val toolbarBackgroundAlpha by remember(scrollState, solidToolbarHeightPx) {
        derivedStateOf {
          if (heroImageHeightPx <= 0) {
            1f
          } else {
            val fadeStart = (heroImageHeightPx - solidToolbarHeightPx).coerceAtLeast(0f)
            val fadeEnd = heroImageHeightPx.toFloat()
            if (fadeStart >= fadeEnd) {
              if (scrollState.value >= fadeEnd) 1f else 0f
            } else {
              ((scrollState.value - fadeStart) / (fadeEnd - fadeStart)).coerceIn(0f, 1f)
            }
          }
        }
      }

      val contentShadowHeight = 12.dp
      Column(
        modifier = Modifier
          .matchParentSize()
          .background(background)
          .verticalScroll(scrollState)
          .padding(bottom = contentShadowHeight)
      ) {
        Box(modifier = Modifier.onSizeChanged { heroImageHeightPx = it.height }) {
          Toolbar(
            backgroundDrawable = drawable,
            showDesignSystemChrome = false,
            showDesignSystemBottomGradient = false
          )
        }

        Column(
          modifier = Modifier
            // Fill the viewport below the hero image. The measured hero height is read while
            // measuring rather than in composition, so measuring the hero doesn't recompose.
            .layout { measurable, constraints ->
              val minHeight = (viewportHeight.toPx() - heroImageHeightPx).roundToInt()
                .coerceIn(constraints.minHeight, constraints.maxHeight)
              val placeable = measurable.measure(constraints.copy(minHeight = minHeight))
              layout(placeable.width, placeable.height) {
                placeable.place(0, 0)
              }
            }
            .padding(horizontal = horizontalPadding)
        ) {
          HeroFormHeaderContent(
            model = model,
            headerToMainContentSpacing = headerToMainContentSpacing
          )

          if (model.scrollContent) {
            Spacer(modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.height(headerToMainContentSpacing))
            FooterContent(
              primaryButton = model.primaryButton,
              secondaryButton = model.secondaryButton,
              tertiaryButton = null
            )
            Spacer(modifier = Modifier.height(HeroBottomContentPadding))
          } else {
            Spacer(modifier = Modifier.height(HeroBottomContentPadding))
          }
        }
      }

      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(contentShadowHeight)
          .align(Alignment.BottomCenter)
          .background(
            brush = Brush.verticalGradient(
              colors = listOf(Color.Transparent, background)
            )
          )
      )

      HeroStickyToolbar(
        leadingAccessoryModel = model.leadingAccessory,
        horizontalPadding = horizontalPadding,
        background = background,
        backgroundAlpha = toolbarBackgroundAlpha
      )
    }

    if (!model.scrollContent) {
      Column(
        modifier = Modifier
          .background(background)
          .padding(top = 12.dp, bottom = 28.dp)
          .padding(horizontal = horizontalPadding)
      ) {
        FooterContent(
          primaryButton = model.primaryButton,
          secondaryButton = model.secondaryButton,
          tertiaryButton = null
        )
      }
    }
  }
}

/**
 * Expanded-window version of [HeroFormScreenCompact]: the hero image sits in the left pane, scaled
 * to fit, under a plain toolbar. The headline, subline and callout are top aligned in the right
 * pane and scroll when needed, regardless of [HeroFormBodyModel.scrollContent]. The footer buttons
 * are pinned to the bottom of the right pane.
 */
@Composable
private fun HeroFormScreenTwoPane(
  model: HeroFormBodyModel,
  drawable: DrawableResource,
  background: Color,
  headerToMainContentSpacing: Dp,
  scrollState: ScrollState,
) {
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
        .padding(top = collapsibleToolbarTopPadding(), bottom = HeroToolbarBottomPadding)
        .height(HeroToolbarHeight)
    ) {
      Toolbar(
        model = ToolbarModel(leadingAccessory = model.leadingAccessory),
        showDesignSystemChrome = false
      )
    }

    TwoPaneRow(
      modifier = Modifier.weight(1f),
      start = {
        Image(
          painter = painterResource(drawable),
          contentDescription = null,
          modifier = Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .clip(RoundedCornerShape(HeroTwoPaneImageCornerRadius)),
          contentScale = ContentScale.Fit
        )
      },
      end = {
        TwoPaneContentWithFooter(
          background = background,
          scrollState = scrollState,
          footer = {
            FooterContent(
              primaryButton = model.primaryButton,
              secondaryButton = model.secondaryButton,
              tertiaryButton = null
            )
          }
        ) {
          HeroFormHeaderContent(
            model = model,
            headerToMainContentSpacing = headerToMainContentSpacing
          )
        }
      }
    )
  }
}

/** Headline, subline and optional callout, shared by the compact and two-pane layouts. */
@Suppress("MultipleEmitters")
@Composable
private fun HeroFormHeaderContent(
  model: HeroFormBodyModel,
  headerToMainContentSpacing: Dp,
) {
  Label(
    modifier = Modifier.padding(top = HeroLargeTitleTopSpacing),
    text = model.headline,
    type = LabelType.Title1
  )
  Spacer(modifier = Modifier.height(HeroHeadlineToSublineSpacing))
  Label(
    text = model.subline,
    type = LabelType.Body2Regular,
    treatment = LabelTreatment.Secondary
  )
  model.callout?.let {
    Spacer(modifier = Modifier.height(headerToMainContentSpacing))
    Callout(model = it)
  }
}

@Composable
private fun HeroStickyToolbar(
  leadingAccessoryModel: ToolbarAccessoryModel?,
  horizontalPadding: Dp,
  background: Color,
  backgroundAlpha: Float,
) {
  val topPadding = collapsibleToolbarTopPadding()
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .height(
        topPadding +
          HeroToolbarHeight +
          HeroToolbarBottomPadding +
          HeroToolbarBottomGradientHeight
      )
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(topPadding + HeroToolbarHeight + HeroToolbarBottomPadding)
        .let {
          if (backgroundAlpha > 0f) {
            it.background(background.copy(alpha = background.alpha * backgroundAlpha))
          } else {
            it
          }
        }
    ) {
      Box(
        modifier = Modifier
          .padding(
            top = topPadding,
            start = horizontalPadding,
            end = horizontalPadding
          )
          .fillMaxWidth()
          .height(HeroToolbarHeight)
      ) {
        Toolbar(
          model = ToolbarModel(leadingAccessory = leadingAccessoryModel),
          showDesignSystemChrome = false
        )
      }
    }

    if (backgroundAlpha > 0f) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .height(HeroToolbarBottomGradientHeight)
          .align(Alignment.BottomCenter)
          .background(
            brush = Brush.verticalGradient(
              colors = listOf(
                background.copy(alpha = background.alpha * backgroundAlpha),
                background.copy(alpha = background.alpha * backgroundAlpha * 0.65f),
                Color.Transparent
              )
            )
          )
      )
    }
  }
}

private fun HeroContent.drawable(): DrawableResource =
  when (this) {
    HeroContent.InheritanceSetup -> Res.drawable.beneficiary_onboarding_start
    HeroContent.InheritanceExplainer -> Res.drawable.how_inheritance_works
    HeroContent.PromoCodeHeader -> Res.drawable.bitkey_gallery
  }

private val HeroToolbarHeight = 48.dp
private val HeroToolbarBottomPadding = 8.dp
private val HeroToolbarBottomGradientHeight = 20.dp
private val HeroLargeTitleTopSpacing = 24.dp
private val HeroHeadlineToSublineSpacing = 8.dp
private val HeroBottomContentPadding = 24.dp
private val HeroTwoPaneImageCornerRadius = 16.dp
