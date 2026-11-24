package build.wallet.statemachine.money.currency

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The Appearance hero drawn on an iPhone Duo: Home on the folded (outer) display, or on the
 * unfolded (inner) one in landscape, with a button that folds and unfolds it.
 *
 * The Duo opens like a book. The folded display is the outside of a cover hinged on its left edge;
 * unfolding swings the cover 180° about the hinge, so its inside becomes the left half of the inner
 * display and the right half is the side underneath. Each display is laid out at its real size in
 * points, so Home is drawn as it is on each (one column folded, two panes unfolded), then the
 * device is scaled into the hero.
 *
 * Sizes and corner radii come from Xcode's iPhone Duo simulator profile
 * (`iPhone Duo.simdevicetype`, model iPhone19,4); the status strip is measured from screenshots of
 * the device. The display masks there have no camera cutout, so none is drawn.
 */
@Composable
internal fun IPhoneDuoMoneyHomeHero(
  hero: MoneyHomeHeroModel,
  duo: IPhoneDuoMockupModel,
  modifier: Modifier = Modifier,
) {
  val unfoldProgress by animateFloatAsState(
    targetValue = if (duo.isUnfolded) 1f else 0f,
    animationSpec = tween(durationMillis = 700, easing = FastOutSlowInEasing),
    label = "unfoldProgress"
  )

  val sectionSpec = tween<Float>(durationMillis = 300, easing = HeroEasing)
  val zoom by animateFloatAsState(
    targetValue = hero.selectedSection.heroScale,
    animationSpec = sectionSpec,
    label = "zoom"
  )
  val balanceScale by animateFloatAsState(
    targetValue = hero.selectedSection.heroBalanceScale,
    animationSpec = sectionSpec,
    label = "balanceScale"
  )
  // Zoomed in, centers the balance, which sits left of the device's center: beside the status
  // strip folded, and in the left pane unfolded, where it's lower too.
  val balanceFocus by animateFloatAsState(
    targetValue = when (hero.selectedSection) {
      AppearanceSection.DISPLAY -> 0f
      AppearanceSection.CURRENCY, AppearanceSection.PRIVACY -> 1f
    },
    animationSpec = sectionSpec,
    label = "balanceFocus"
  )
  val priceGraphProgress by animateFloatAsState(
    targetValue = if (hero.isPriceGraphEnabled) 1f else 0f,
    animationSpec = sectionSpec,
    label = "priceGraphProgress"
  )
  val deviceTop by animateDpAsState(
    targetValue = when (hero.selectedSection) {
      AppearanceSection.DISPLAY -> 10.dp
      AppearanceSection.CURRENCY, AppearanceSection.PRIVACY -> 40.dp
    },
    animationSpec = tween(durationMillis = 300, easing = HeroEasing),
    label = "deviceTop"
  )

  Box(
    modifier = modifier
      // The same height as the iPhone art. The device is about as tall unfolded, and wider.
      .height(200.dp)
      .clip(RoundedCornerShape(12.dp))
      .background(WalletTheme.colors.subtleBackground)
  ) {
    IPhoneDuoDevice(
      hero = hero,
      unfoldProgress = { unfoldProgress },
      // Draws the balance at a fixed size in the hero, whatever the device's scale: larger than the
      // iPhone art draws it, as the Duo's displays are larger, and larger still unfolded, where
      // it has a pane to itself.
      balanceScale = {
        val duoScale = FOLDED_BALANCE_SCALE +
          (UNFOLDED_BALANCE_SCALE - FOLDED_BALANCE_SCALE) * unfoldProgress
        balanceScale * duoScale / (zoom * DevicePointScale)
      },
      priceGraphProgress = { priceGraphProgress },
      modifier = Modifier
        .align(Alignment.TopCenter)
        .wrapContentSize(Alignment.TopCenter, unbounded = true)
        .graphicsLayer {
          transformOrigin = TransformOrigin(0.5f, 0f)
          scaleX = zoom * DevicePointScale
          scaleY = zoom * DevicePointScale
          val balanceDrop = unfoldedBalanceDrop(priceGraphProgress).toPx() * unfoldProgress
          translationY = deviceTop.toPx() - balanceDrop * zoom * DevicePointScale * balanceFocus
          val balanceOffset = lerp(FoldedBalanceOffset, UnfoldedBalanceOffset, unfoldProgress)
          translationX = -balanceOffset.toPx() * zoom * DevicePointScale * balanceFocus
        }
    )

    FoldToggle(
      isUnfolded = duo.isUnfolded,
      onClick = duo.onToggleFold,
      modifier = Modifier
        .align(Alignment.BottomEnd)
        // The touch target's height already insets the pill from the bottom.
        .padding(end = 8.dp)
    )
  }
}

/**
 * The device at its real size, in a box as wide as it is unfolded with the hinge down the middle.
 * [unfoldProgress] runs from 0 (folded) to 1 (unfolded).
 */
@Composable
private fun IPhoneDuoDevice(
  hero: MoneyHomeHeroModel,
  unfoldProgress: () -> Float,
  balanceScale: () -> Float,
  priceGraphProgress: () -> Float,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier = modifier
      .requiredSize(UnfoldedDeviceWidth, FoldedDeviceHeight)
      // Both halves draw the balance, so read it once here, as the iPhone art's balance reads.
      .clearAndSetSemantics {
        contentDescription = if (hero.isHidden) {
          "money home hero, value is hidden"
        } else {
          "money home hero, ${hero.primaryAmount}, ${hero.secondaryAmount}"
        }
      }
      // Folded, the device is only the cover, right of the hinge. Keep it centered.
      .graphicsLayer {
        translationX = -(1f - unfoldProgress()) * (FoldedDeviceWidth / 2).toPx()
      }
  ) {
    // The inner display's right half, under the cover.
    InnerDisplayHalf(
      hero = hero,
      isStart = false,
      balanceScale = balanceScale,
      priceGraphProgress = priceGraphProgress,
      modifier = Modifier
        .align(Alignment.CenterEnd)
        .graphicsLayer { alpha = if (unfoldProgress() > 0f) 1f else 0f }
    )

    // The cover's inside, the inner display's left half. Folded over the right half until the
    // cover passes upright.
    InnerDisplayHalf(
      hero = hero,
      isStart = true,
      balanceScale = balanceScale,
      priceGraphProgress = priceGraphProgress,
      modifier = Modifier
        .align(Alignment.CenterStart)
        .graphicsLayer {
          transformOrigin = TransformOrigin(1f, 0.5f)
          rotationY = 180f * (1f - unfoldProgress())
          cameraDistance = COVER_CAMERA_DISTANCE * density
          alpha = if (unfoldProgress() > 0.5f) 1f else 0f
        }
    )

    // The cover's outside, the folded display, swinging left about the hinge.
    OuterDisplay(
      hero = hero,
      balanceScale = balanceScale,
      priceGraphProgress = priceGraphProgress,
      modifier = Modifier
        .align(Alignment.CenterStart)
        .offset(x = UnfoldedDeviceWidth / 2)
        .graphicsLayer {
          transformOrigin = TransformOrigin(0f, 0.5f)
          rotationY = -180f * unfoldProgress()
          cameraDistance = COVER_CAMERA_DISTANCE * density
          alpha = if (unfoldProgress() <= 0.5f) 1f else 0f
        }
    )
  }
}

/** The folded display: one column of Home beside the status strip. */
@Composable
private fun OuterDisplay(
  hero: MoneyHomeHeroModel,
  balanceScale: () -> Float,
  priceGraphProgress: () -> Float,
  modifier: Modifier = Modifier,
) {
  DeviceFrame(
    screenShape = RoundedCornerShape(
      topStart = FoldedHingeCornerRadius,
      bottomStart = FoldedHingeCornerRadius,
      topEnd = FoldedOuterCornerRadius,
      bottomEnd = FoldedOuterCornerRadius
    ),
    hingeCornerRadius = FoldedHingeCornerRadius,
    outerCornerRadius = FoldedOuterCornerRadius,
    framesHinge = true,
    isStart = false,
    modifier = modifier.size(FoldedDeviceWidth, FoldedDeviceHeight)
  ) {
    Row(modifier = Modifier.fillMaxSize()) {
      Column(
        modifier = Modifier
          .weight(1f)
          .fillMaxHeight()
          .wrapContentHeight(Alignment.Top, unbounded = true)
          .padding(horizontal = 20.dp)
      ) {
        HomeTitle()
        BalanceAndCards(
          hero = hero,
          balanceScale = balanceScale,
          priceGraphProgress = priceGraphProgress
        )
        ActivityPane()
      }
      IPhoneDuoStatusStrip(
        top = FoldedStatusStripTop,
        hasMoneyMovementActions = hero.actions.isNotEmpty(),
        modifier = Modifier
          .width(StatusStripWidth)
          .fillMaxHeight()
      )
    }
  }
}

/**
 * One half of the unfolded display, [isStart] or end of the hinge. Both draw the whole display
 * and clip to their half, so the two meet seamlessly when flat.
 */
@Composable
private fun InnerDisplayHalf(
  hero: MoneyHomeHeroModel,
  isStart: Boolean,
  balanceScale: () -> Float,
  priceGraphProgress: () -> Float,
  modifier: Modifier = Modifier,
) {
  DeviceFrame(
    screenShape = if (isStart) {
      RoundedCornerShape(topStart = UnfoldedCornerRadius, bottomStart = UnfoldedCornerRadius)
    } else {
      RoundedCornerShape(topEnd = UnfoldedCornerRadius, bottomEnd = UnfoldedCornerRadius)
    },
    hingeCornerRadius = 0.dp,
    outerCornerRadius = UnfoldedCornerRadius,
    framesHinge = false,
    isStart = isStart,
    modifier = modifier.size(UnfoldedDeviceWidth / 2, UnfoldedDeviceHeight)
  ) {
    Box(modifier = Modifier.fillMaxSize().clipToBounds()) {
      InnerDisplay(
        hero = hero,
        balanceScale = balanceScale,
        priceGraphProgress = priceGraphProgress,
        modifier = Modifier
          .wrapContentSize(
            align = if (isStart) Alignment.TopStart else Alignment.TopEnd,
            unbounded = true
          )
          .requiredSize(UnfoldedScreenWidth, UnfoldedScreenHeight)
      )
    }
  }
}

/** The unfolded display: Home in two panes, as on an expanded window, beside the status strip. */
@Composable
private fun InnerDisplay(
  hero: MoneyHomeHeroModel,
  balanceScale: () -> Float,
  priceGraphProgress: () -> Float,
  modifier: Modifier = Modifier,
) {
  // The panes split at the crease, as [TwoPaneRow] splits Home there.
  Box(modifier = modifier.background(WalletTheme.colors.background)) {
    Box(
      modifier = Modifier
        .offset(x = AdaptiveLayout.OuterPadding)
        .width(UnfoldedStartPaneWidth)
        .fillMaxHeight()
    ) {
      // Pinned at the top, like Home's toolbar, with the balance centered below it.
      HomeTitle()
      Column(
        modifier = Modifier
          .align(Alignment.Center)
          .fillMaxWidth()
      ) {
        Spacer(modifier = Modifier.height(HomeTitleHeight))
        BalanceAndCards(
          hero = hero,
          balanceScale = balanceScale,
          priceGraphProgress = priceGraphProgress
        )
      }
    }
    Column(
      modifier = Modifier
        .offset(x = UnfoldedEndPaneStart)
        .width(UnfoldedEndPaneWidth)
        .fillMaxHeight()
        .wrapContentHeight(Alignment.Top, unbounded = true)
        .padding(top = 80.dp)
    ) {
      ActivityPane()
    }
    IPhoneDuoStatusStrip(
      top = UnfoldedStatusStripTop,
      hasMoneyMovementActions = hero.actions.isNotEmpty(),
      modifier = Modifier
        .align(Alignment.TopEnd)
        .width(StatusStripWidth)
        .fillMaxHeight()
    )
  }
}

/**
 * A bezel and rim around [content], following the display's corners. The inner display's halves
 * leave the hinge side open ([framesHinge] false) so they join into one display.
 */
@Composable
private fun DeviceFrame(
  screenShape: Shape,
  hingeCornerRadius: Dp,
  outerCornerRadius: Dp,
  framesHinge: Boolean,
  isStart: Boolean,
  modifier: Modifier = Modifier,
  content: @Composable () -> Unit,
) {
  fun shape(inset: Dp) =
    if (isStart) {
      RoundedCornerShape(
        topStart = outerCornerRadius + inset,
        bottomStart = outerCornerRadius + inset,
        topEnd = hingeCornerRadius,
        bottomEnd = hingeCornerRadius
      )
    } else {
      RoundedCornerShape(
        topStart = if (framesHinge) hingeCornerRadius + inset else 0.dp,
        bottomStart = if (framesHinge) hingeCornerRadius + inset else 0.dp,
        topEnd = outerCornerRadius + inset,
        bottomEnd = outerCornerRadius + inset
      )
    }

  fun sides(width: Dp) =
    PaddingValues(
      start = if (isStart || framesHinge) width else 0.dp,
      end = if (!isStart) width else 0.dp,
      top = width,
      bottom = width
    )

  Box(
    modifier = modifier
      .background(color = WalletTheme.colors.foreground30, shape = shape(DeviceFrame))
      .padding(sides(DeviceRim))
      .background(color = Color.Black, shape = shape(DeviceBezel))
      .padding(sides(DeviceBezel))
      .clip(screenShape)
      .background(WalletTheme.colors.background)
  ) {
    content()
  }
}

@Composable
private fun HomeTitle() {
  Box(
    modifier = Modifier
      .height(HomeTitleHeight)
      .padding(top = 32.dp)
  ) {
    Label(text = "Home", type = LabelType.Title1)
  }
}

/** The balance and price card, below the title folded and in the left pane unfolded. */
// Emits into the caller's Column, so the panes can share it folded.
@Suppress("MultipleEmitters")
@Composable
private fun BalanceAndCards(
  hero: MoneyHomeHeroModel,
  balanceScale: () -> Float,
  priceGraphProgress: () -> Float,
) {
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .height(BalanceHeight),
    contentAlignment = Alignment.Center
  ) {
    hero.HeroBalance(
      modifier = Modifier.graphicsLayer {
        scaleX = balanceScale()
        scaleY = balanceScale()
      }
    )
  }

  // On the Duo, Home's money movement buttons are in the vertical bar instead (see
  // [IPhoneDuoStatusStrip]), so there's no row of them here.
  // Grows in and out as the price graph is shown and hidden, moving what's below with it.
  Column(modifier = Modifier.revealHeight(priceGraphProgress)) {
    PriceCardPlaceholder()
    Spacer(modifier = Modifier.height(PriceCardBottom))
  }
}

/** Takes [progress] (0 to 1) of the content's height, clipping and fading the rest. */
private fun Modifier.revealHeight(progress: () -> Float): Modifier =
  graphicsLayer {
    alpha = progress()
    clip = true
  }.layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0))
    layout(placeable.width, (placeable.height * progress()).roundToInt()) {
      placeable.place(0, 0)
    }
  }

/** Recent activity, below the balance folded and in the right pane unfolded. */
// Emits into the caller's Column, so the panes can share it folded.
@Suppress("MultipleEmitters")
@Composable
private fun ActivityPane() {
  Placeholder(width = 140.dp, height = 16.dp)
  Spacer(modifier = Modifier.height(24.dp))

  repeat(8) {
    ActivityRowPlaceholder()
    Spacer(modifier = Modifier.height(20.dp))
  }
}

@Composable
private fun PriceCardPlaceholder() {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .height(PriceCardHeight)
      .border(width = 2.dp, color = WalletTheme.colors.secondary, shape = RoundedCornerShape(16.dp))
      .padding(16.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Placeholder(width = 120.dp, height = 14.dp)
      Placeholder(width = 96.dp, height = 20.dp)
      Placeholder(width = 64.dp, height = 12.dp)
    }
    Spacer(modifier = Modifier.width(16.dp))
    val graphColor = WalletTheme.colors.foreground30
    Canvas(
      modifier = Modifier
        .weight(1f)
        .fillMaxHeight()
    ) {
      val path = Path()
      PriceGraphPoints.forEachIndexed { index, (x, y) ->
        val point = Offset(x * size.width, y * size.height)
        if (index == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
      }
      drawPath(
        path = path,
        color = graphColor,
        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
      )
    }
  }
}

@Composable
private fun ActivityRowPlaceholder() {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Placeholder(width = 44.dp, height = 44.dp)
    Spacer(modifier = Modifier.width(16.dp))
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Placeholder(width = 120.dp, height = 14.dp)
      Placeholder(width = 64.dp, height = 12.dp)
    }
    Column(
      horizontalAlignment = Alignment.End,
      verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Placeholder(width = 64.dp, height = 14.dp)
      Placeholder(width = 80.dp, height = 12.dp)
    }
  }
}

/**
 * The strip beside the display that iOS puts the status bar in on the Duo, with Home's controls
 * in the system's vertical bar below it. The Move money menu is left out when Home has no money
 * movement actions, as on Lite accounts.
 */
@Composable
private fun IPhoneDuoStatusStrip(
  top: Dp,
  hasMoneyMovementActions: Boolean,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier.padding(top = top, bottom = StatusStripBottom),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Placeholder(width = 12.dp, height = 12.dp)
    Spacer(modifier = Modifier.height(8.dp))
    Placeholder(width = 36.dp, height = 14.dp)
    Spacer(modifier = Modifier.height(10.dp))
    Box(
      modifier = Modifier
        .size(40.dp)
        .border(width = 4.dp, color = WalletTheme.colors.secondary, shape = CircleShape)
    )
    Spacer(modifier = Modifier.height(20.dp))
    // Settings
    Placeholder(width = 48.dp, height = 48.dp)
    Spacer(modifier = Modifier.weight(1f))
    // Move money, then the tabs
    if (hasMoneyMovementActions) {
      Placeholder(width = 48.dp, height = 48.dp)
      Spacer(modifier = Modifier.height(12.dp))
    }
    Placeholder(width = 48.dp, height = 98.dp)
  }
}

@Composable
private fun Placeholder(
  width: Dp,
  height: Dp,
) {
  Box(
    modifier = Modifier
      .size(width = width, height = height)
      .background(color = WalletTheme.colors.secondary, shape = CircleShape)
  )
}

@Composable
private fun FoldToggle(
  isUnfolded: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val interactionSource = remember { MutableInteractionSource() }
  // A full-size touch target around the compact pill, which shows the press.
  Box(
    modifier = modifier
      .sizeIn(minWidth = FoldToggleTouchTarget, minHeight = FoldToggleTouchTarget)
      .clickable(
        interactionSource = interactionSource,
        indication = null,
        role = Role.Button,
        onClick = onClick
      ),
    contentAlignment = Alignment.Center
  ) {
    Box(
      modifier = Modifier
        .clip(CircleShape)
        .background(WalletTheme.colors.background)
        .indication(interactionSource, LocalIndication.current)
        .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
      FoldToggleLabel(isUnfolded = isUnfolded)
    }
  }
}

/**
 * The toggle's action, "Fold" while unfolded and "Unfold" while folded. The words share "old", so
 * only the start changes: "Unf" squeezes into "F" as the device unfolds, and stretches back out
 * as it folds, while the pill resizes to fit.
 */
@Composable
private fun FoldToggleLabel(isUnfolded: Boolean) {
  val foldProgress by animateFloatAsState(
    targetValue = if (isUnfolded) 1f else 0f,
    animationSpec = tween(FOLD_TOGGLE_DURATION_MILLIS, easing = FastOutSlowInEasing),
    label = "foldToggleLabel"
  )
  Row(
    modifier = Modifier.clearAndSetSemantics {
      contentDescription = if (isUnfolded) "Fold" else "Unfold"
    }
  ) {
    Layout(
      content = {
        Label(text = "Unf", type = LabelType.Body4Medium)
        Label(text = "F", type = LabelType.Body4Medium)
      }
    ) { measurables, _ ->
      val unfold = measurables[0].measure(Constraints())
      val fold = measurables[1].measure(Constraints())
      // Read while laying out, so the tween only relayouts the label.
      val progress = foldProgress
      val width = (unfold.width + (fold.width - unfold.width) * progress).roundToInt()
      layout(width, max(unfold.height, fold.height)) {
        unfold.placeWithLayer(0, 0) {
          transformOrigin = TransformOrigin(0f, 0.5f)
          scaleX = width.toFloat() / unfold.width
          alpha = 1f - progress
        }
        fold.placeWithLayer(0, 0) {
          transformOrigin = TransformOrigin(0f, 0.5f)
          scaleX = width.toFloat() / fold.width
          alpha = progress
        }
      }
    }
    Label(text = "old", type = LabelType.Body4Medium)
  }
}

private val FoldToggleTouchTarget = 48.dp
private const val FOLD_TOGGLE_DURATION_MILLIS = 400

// Display sizes and corner radii in points, from the simulator profile. Folded is portrait and
// unfolded is landscape, as each is held. Folded, the corners on the hinge side are smaller.
private val FoldedScreenWidth = 466.dp
private val FoldedScreenHeight = 678.dp
private val FoldedHingeCornerRadius = 8.dp
private val FoldedOuterCornerRadius = 59.dp
private val UnfoldedScreenWidth = 951.dp
private val UnfoldedScreenHeight = 669.dp
private val UnfoldedCornerRadius = 55.dp

// The status strip on the display's trailing edge, measured on a device. Its top differs folded
// and unfolded; the bottom keeps the vertical bar clear of the display's corner.
private val StatusStripWidth = 96.dp
private val FoldedStatusStripTop = 72.dp
private val UnfoldedStatusStripTop = 24.dp
private val StatusStripBottom = 26.dp

private val DeviceBezel = 9.dp
private val DeviceRim = 5.dp
private val DeviceFrame = DeviceBezel + DeviceRim

private val FoldedDeviceWidth = FoldedScreenWidth + DeviceFrame * 2
private val FoldedDeviceHeight = FoldedScreenHeight + DeviceFrame * 2
// Unfolded, the frame runs round the outside only, not down the hinge.
private val UnfoldedDeviceWidth = UnfoldedScreenWidth + DeviceFrame * 2
private val UnfoldedDeviceHeight = UnfoldedScreenHeight + DeviceFrame * 2

// Unfolded, Home's panes keep the outer padding from the display's edges and half the pane gap
// from the crease, as [TwoPaneRow] places them. The status strip is outside them.
private val UnfoldedStartPaneWidth =
  UnfoldedScreenWidth / 2 - AdaptiveLayout.PaneGap / 2 - AdaptiveLayout.OuterPadding
private val UnfoldedEndPaneStart = UnfoldedScreenWidth / 2 + AdaptiveLayout.PaneGap / 2
private val UnfoldedEndPaneWidth =
  UnfoldedScreenWidth - StatusStripWidth - AdaptiveLayout.OuterPadding - UnfoldedEndPaneStart

// Room for the title's line on either theme, below its top padding.
private val HomeTitleHeight = 68.dp
private val BalanceHeight = 140.dp
private val PriceCardHeight = 112.dp
private val PriceCardBottom = 32.dp

// How far the balance's center sits from the device's center, in points.
private val FoldedBalanceOffset = -StatusStripWidth / 2
private val UnfoldedBalanceOffset =
  -(UnfoldedScreenWidth / 2 - AdaptiveLayout.OuterPadding - UnfoldedStartPaneWidth / 2)

/**
 * How much lower the balance sits unfolded than folded, in points. Folded, it's under the title;
 * unfolded, it's centered in the left pane with the title's height above it. [priceGraphProgress]
 * is how far the price card has grown in.
 */
private fun unfoldedBalanceDrop(priceGraphProgress: Float): Dp {
  val cardsHeight = (PriceCardHeight + PriceCardBottom) * priceGraphProgress
  val centeredHeight = HomeTitleHeight + BalanceHeight + cardsHeight
  // The unfolded display sits centered on the folded one's height.
  return (FoldedScreenHeight - centeredHeight) / 2
}

/** How far the camera sits from the cover as it swings, in multiples of the density. */
private const val COVER_CAMERA_DISTANCE = 48f

/** How much larger than on the iPhone art the balance draws, folded and unfolded. */
private const val FOLDED_BALANCE_SCALE = 1.25f
private const val UNFOLDED_BALANCE_SCALE = 1.6f

/** Scales the folded device to the 200dp the iPhone art fills. */
private val DevicePointScale = 200f / FoldedDeviceHeight.value

/** A price line, as fractions of the graph's width and height. */
private val PriceGraphPoints = listOf(
  0f to .25f,
  .08f to .3f,
  .14f to .2f,
  .2f to .45f,
  .26f to .4f,
  .3f to .8f,
  .36f to .6f,
  .44f to .65f,
  .52f to .62f,
  .6f to .75f,
  .68f to .7f,
  .76f to .82f,
  .84f to .76f,
  .92f to .85f,
  1f to .7f
)
