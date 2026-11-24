package build.wallet.ui.app.qrcode

import androidx.compose.foundation.layout.union
import build.wallet.ui.components.layout.bottomBar
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.Modifier
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Rect
import build.wallet.ui.app.VerticalBarHost
import build.wallet.ui.app.VerticalBarTapPoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.hypot
import kotlin.time.Duration.Companion.milliseconds
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import build.wallet.ui.app.LocalVerticalBarHost
import build.wallet.ui.app.VerticalBarItem
import build.wallet.ui.app.VerticalBarModel
import build.wallet.ui.app.showInVerticalBar
import build.wallet.ui.components.screen.LocalIsCoveredBySheet
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.send.QrCodeScanBodyModel
import build.wallet.ui.components.button.OrderedButtonPair
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment.Unspecified
import build.wallet.ui.components.label.labelStyle
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.compose.thenIf
import build.wallet.ui.components.layout.TwoPaneContentWithFooter
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.toolbar.Toolbar
import build.wallet.ui.components.toolbar.ToolbarAccessory
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.icon.*
import build.wallet.ui.model.icon.IconButtonModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.system.BackHandler
import build.wallet.ui.theme.LocalTheme
import build.wallet.ui.theme.Theme
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType

private val qrCodeViewfinderMargin = 48.dp
private val qrCodeViewfinderBorderRadius = 40.dp
private val ViewFinderStrokeWidth = 3.dp
private val dynamicIslandIntroWidth = 120.dp
private val dynamicIslandIntroHeight = 36.dp
private val dynamicIslandFallbackTopMargin = 11.dp
private val dynamicIslandReferenceSafeAreaTop = 59.dp
private val dynamicIslandPortalEdgeMargin = 15.dp
private val dynamicIslandPortalBorderRadius = 40.dp
private val dynamicIslandPortalReticleLabelSpacing = 24.dp
private val qrCodeScanScrimColor = Color.Black.copy(alpha = 0.6f)
private val dynamicIslandPortalDarkThemeBorderColor = Color.White.copy(alpha = 0.2f)
private val dynamicIslandPortalBorderWidth = 1.dp
private val dynamicIslandPortalRingOutset = 6.dp
// Ease in and out, so the portal starts slowly from the Dynamic Island and settles slowly into it.
private val dynamicIslandEaseInOut = CubicBezierEasing(0.65f, 0f, 0.35f, 1f)
private const val DYNAMIC_ISLAND_OPEN_DURATION_MILLIS = 460
private const val DYNAMIC_ISLAND_CLOSE_DURATION_MILLIS = 340
private const val DYNAMIC_ISLAND_SCANNER_FADE_START_PROGRESS = 0.12f
private const val DYNAMIC_ISLAND_INTRO_LABEL_FADE_END_PROGRESS = 0.42f
private const val DYNAMIC_ISLAND_RING_FADE_DURATION_MILLIS = 200
private const val DYNAMIC_ISLAND_SCAN_PROMPT = "Scan a QR code"
private const val PORTAL_CROSSFADE_DURATION_MILLIS = 250
private const val VERTICAL_BAR_CLOSE_ID = "qr_scanner_close"
/** Margin [QrCodeScanWidgets] leaves around its toolbar, caption and buttons. */
private val qrCodeScanWidgetsMargin = 20.dp
/** Out of a bar button, the portal has less far to grow than out of the Dynamic Island. */
private const val VERTICAL_BAR_OPEN_DURATION_MILLIS = 380
private const val VERTICAL_BAR_ANCHOR_TIMEOUT_MILLIS = 300
/** How far through opening out of the bar the portal has faded fully in. */
private const val VERTICAL_BAR_PORTAL_FADE_IN_PROGRESS = 0.25f
/** How far the portal's path bows upward, as a share of the distance it travels. */
private const val VERTICAL_BAR_PORTAL_CURVE_BOW = 0.25f

/**
 * How far the viewfinder grows down ahead of growing across as it opens. 0 is in step, and the
 * sides' progress stays within (1 + sweep) / (1 - sweep) of each other's.
 */
private const val VERTICAL_BAR_PORTAL_SWEEP = 0.2f

/**
 * Room the vertical bar's portal leaves below itself for the caption and up to two action buttons,
 * above the navigation bar.
 */
private val verticalBarPortalBottomReserve = 220.dp

@Composable
fun QrCodeScanScreen(
  modifier: Modifier = Modifier,
  model: QrCodeScanBodyModel,
  scannerToolbarAlpha: Float = 1f,
  applySystemBarsPadding: Boolean = true,
) {
  val viewfinderStrokeColor by animateColorAsState(
    targetValue = if (model.isScanSuccess) WalletTheme.colors.positiveForeground else Color.White,
    label = "qr-code-scan-viewfinder-stroke-color"
  )

  BackHandler(onBack = model.onClose)
  BoxWithConstraints(
    modifier = modifier
      .fillMaxSize()
      .background(Color.Black)
  ) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      QrCodeScanTwoPaneLayout(
        model = model,
        viewfinderStrokeColor = viewfinderStrokeColor,
        scannerToolbarAlpha = scannerToolbarAlpha,
        applySystemBarsPadding = applySystemBarsPadding
      )
    } else {
      NativeQrCodeScanner(model = model)
      QrCodeScanViewFinder(strokeColor = viewfinderStrokeColor)
      QrCodeScanWidgets(
        model = model,
        scannerToolbarAlpha = scannerToolbarAlpha,
        applySystemBarsPadding = applySystemBarsPadding
      )
    }
  }
}

/**
 * Expanded-window version of [QrCodeScanScreen]: the close button, headline and caption sit at the
 * top of the left pane. The right pane has a square camera preview across its width at the top,
 * and the actions at its bottom.
 *
 * The native scanner fills its parent, so the clipped square sizes the camera preview; the
 * viewfinder is sized from its shorter side so it always fits.
 */
@Composable
private fun QrCodeScanTwoPaneLayout(
  model: QrCodeScanBodyModel,
  viewfinderStrokeColor: Color,
  scannerToolbarAlpha: Float,
  applySystemBarsPadding: Boolean,
) {
  val systemBarsModifier =
    if (applySystemBarsPadding) Modifier.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top).union(WindowInsets.bottomBar)) else Modifier
  // Where the headline starts and where the right pane starts, so the camera can line up with it.
  var headlineTopInRoot by remember { mutableStateOf<Float?>(null) }
  var endPaneTopInRoot by remember { mutableStateOf<Float?>(null) }
  val density = LocalDensity.current
  val cameraTopPadding = headlineTopInRoot?.let { headlineTop ->
    endPaneTopInRoot?.let { paneTop -> with(density) { (headlineTop - paneTop).toDp() } }
  } ?: 0.dp

  TwoPaneRow(
    start = {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .then(systemBarsModifier)
          .padding(vertical = 20.dp)
      ) {
        Toolbar(
          modifier = Modifier
            .alpha(scannerToolbarAlpha)
            .background(color = Color.Transparent),
          designSystemChromeBackgroundColor = Color.Transparent,
          showDesignSystemBottomGradient = false,
          leadingContent = {
            QrCodeScanCloseAccessory(onClose = model.onClose)
          }
        )
        Spacer(Modifier.height(16.dp))
        TwoPaneContentWithFooter(
          modifier = Modifier.onGloballyPositioned { headlineTopInRoot = it.positionInRoot().y },
          background = Color.Black,
          verticalArrangement = Arrangement.spacedBy(8.dp),
          footer = null
        ) {
          model.headline?.let { headline ->
            Label(
              modifier = Modifier.alpha(scannerToolbarAlpha),
              text = headline,
              style =
                WalletTheme.labelStyle(
                  type = LabelType.Title1,
                  textColor = WalletTheme.colors.translucentForeground,
                  treatment = Unspecified
                )
            )
          }
          model.reticleLabel?.let { caption ->
            Label(
              text = caption,
              style =
                WalletTheme.labelStyle(
                  type = LabelType.Body2Bold,
                  textColor = WalletTheme.colors.translucentForeground,
                  treatment = Unspecified
                )
            )
          }
        }
      }
    },
    end = {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .onGloballyPositioned { endPaneTopInRoot = it.positionInRoot().y }
          // The headline's offset already includes the top system bar inset.
          .padding(top = cameraTopPadding)
          .thenIf(applySystemBarsPadding) {
            Modifier.windowInsetsPadding(WindowInsets.bottomBar)
          }
          .padding(bottom = AdaptiveLayout.FooterBottomPadding),
        verticalArrangement = Arrangement.SpaceBetween
      ) {
        // Square camera across the full column, top aligned with the headline on the left. The
        // viewfinder is the camera's own edge, with no scrim around it. When the actions below
        // leave less height than that, the square shrinks to fit above them instead.
        Box(
          modifier = Modifier
            .weight(1f, fill = false)
            .align(Alignment.CenterHorizontally)
            .aspectRatio(1f)
            .clip(RoundedCornerShape(qrCodeViewfinderBorderRadius))
        ) {
          NativeQrCodeScanner(model = model)
          QrCodeScanViewFinderOverlay(
            strokeColor = viewfinderStrokeColor,
            fitShorterSide = true,
            margin = 0.dp
          )
        }
        if (model.showActionButtons) {
          Column {
            Spacer(modifier = Modifier.height(AdaptiveLayout.ContentToFooterSpacing))
            OrderedButtonPair(
              primary = model.primaryButton,
              secondary = model.secondaryButton,
              spacing = 16.dp,
              renderButton = {
                build.wallet.ui.components.button.Button(
                  qrCodeActionButtonModel(buttonModel = it)
                )
              }
            )
          }
        }
      }
    }
  )
}

@Composable
fun DynamicIslandQrScannerPortalScreen(
  modifier: Modifier = Modifier,
  model: QrCodeScanBodyModel?,
  isClosing: Boolean,
  onClose: () -> Unit,
  onClosed: () -> Unit,
  origin: QrScannerPortalOrigin = QrScannerPortalOrigin.DynamicIsland,
  content: @Composable () -> Unit,
) {
  val fromVerticalBar = origin == QrScannerPortalOrigin.VerticalBarButton
  val progress = remember { Animatable(0f) }
  val ringAlpha = remember { Animatable(0f) }
  val currentOnClosed = rememberUpdatedState(onClosed)
  val currentIsClosing = rememberUpdatedState(isClosing)
  val density = LocalDensity.current
  val outsideTapInteractionSource = remember { MutableInteractionSource() }
  val isDarkTheme = LocalTheme.current == Theme.DARK
  val currentIsDarkTheme = rememberUpdatedState(isDarkTheme)
  val (statusBarTopPadding, navigationBarBottomPadding) = portalSystemBarPadding(origin)

  // Bring the status bar back as soon as the portal starts closing so its inset is restored by the
  // time the recipient screen takes over; restoring it on dispose makes that screen jump up and
  // then slide back down as the status bar reappears.
  // The vertical bar holds the status bar beside the scan button the portal grows from, so it stays.
  DynamicIslandScannerStatusBarHiddenEffect(hidden = hidesStatusBar(origin, isClosing))

  fun closePortal() {
    if (!isClosing) {
      onClose()
    }
  }

  BackHandler(onBack = ::closePortal)

  val scannerModel = remember(model, isClosing) {
    model?.copy(
      // The native scanner keeps the callback it was created with and stays up while the portal
      // closes, so check the current closing state rather than the one captured here.
      onQrCodeScanned = { qrCodeData ->
        if (!currentIsClosing.value) {
          model.onQrCodeScanned(qrCodeData)
        }
      },
      onClose = ::closePortal
    )
  }

  // The scanner model is cleared as soon as the portal starts closing. Keep the last one so the
  // caption and action buttons can fade out with the portal instead of disappearing immediately.
  val lastScannerModel = remember { mutableStateOf<QrCodeScanBodyModel?>(null) }
  SideEffect {
    if (scannerModel != null) {
      lastScannerModel.value = scannerModel
    }
  }
  val widgetsModel = scannerModel ?: lastScannerModel.value

  VerticalBarPortalChrome(enabled = fromVerticalBar, progress = { progress.value }, onClose = ::closePortal)
  val verticalBarHost = LocalVerticalBarHost.current
  val barState = remember { VerticalBarPortalState() }
  var portalOriginInRoot by remember { mutableStateOf(Offset.Zero) }
  // Only from the vertical bar for now; the Dynamic Island portal keeps its motion as it was.
  val reduceMotion = rememberReducesPortalMotion(fromVerticalBar)

  LaunchedEffect(isClosing) {
    animatePortal(
      isClosing = isClosing,
      barState = barState.takeIf { fromVerticalBar },
      verticalBarHost = verticalBarHost,
      reduceMotion = reduceMotion,
      isDarkTheme = currentIsDarkTheme.value,
      progress = progress,
      ringAlpha = ringAlpha
    )
    if (isClosing) {
      currentOnClosed.value()
    }
  }

  BoxWithConstraints(
    modifier = modifier
      .fillMaxSize()
      .onGloballyPositioned { portalOriginInRoot = it.positionInRoot() }
  ) {
    // The animation is only read in layout and drawing below, so the portal isn't recomposed every
    // frame as it opens and closes.
    val animationProgress = { progress.value.coerceIn(0f, 1f) }

    // Fade the recipient screen out as the portal opens and back in as it closes, so its toolbar
    // and footer button don't show through under the scanner's own caption and action buttons.
    // Fading only changes what's drawn, so also hide it from accessibility services; otherwise
    // VoiceOver and Switch Control can still reach its invisible controls behind the scanner.
    Box(
      modifier = Modifier
        .fillMaxSize()
        .clearAndSetSemantics {}
        .graphicsLayer {
          alpha = 1f - animationProgress()
        }
    ) {
      PortalContentLocals(
        fromVerticalBar = fromVerticalBar,
        onAnchorPositioned = { barState.anchorInRoot = it },
        content = content
      )
    }

    val sideInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
    val anchorInPortal = barState.anchorInPortal(density, portalOriginInRoot)
    val portalGeometry = rememberPortalGeometry(
      barState = barState.takeIf { fromVerticalBar },
      portalOriginInRoot = portalOriginInRoot,
      statusBarTopPadding = statusBarTopPadding,
      navigationBarBottomPadding = navigationBarBottomPadding,
      sideInsets = sideInsets
    )
    val crossfades = portalGeometry.crossfades(reduceMotion)
    val portalFrame = {
      if (crossfades) portalGeometry.expandedFrame else portalGeometry.frameAt(animationProgress())
    }
    val alphas = {
      portalAlphas(
        progress = animationProgress(),
        crossfades = crossfades,
        fromVerticalBar = fromVerticalBar,
        isClosing = isClosing
      )
    }
    // Composition only follows whether the scanner shows at all.
    val scannerShown by remember(crossfades) {
      derivedStateOf { portalScannerAlpha(animationProgress(), crossfades) > 0f }
    }

    Box(
      modifier = Modifier
        .fillMaxSize()
        // Beside the bar, which dims itself.
        .thenIf(fromVerticalBar) { Modifier.windowInsetsPadding(sideInsets) }
        .graphicsLayer {
          alpha = animationProgress()
        }
        .background(qrCodeScanScrimColor)
        .clickable(
          indication = null,
          interactionSource = outsideTapInteractionSource,
          onClick = ::closePortal
        )
    )

    Box(
      modifier = Modifier
        .framedAt(portalFrame)
        .graphicsLayer {
          alpha = alphas().portal
          shape = RoundedCornerShape(portalFrame().cornerRadius)
          clip = true
        }
        .clickable(
          indication = null,
          interactionSource = remember { MutableInteractionSource() },
          onClick = {}
        )
        .background(Color.Black)
    ) {
      Box(
        modifier = Modifier
          // Out of the vertical bar, the camera is laid out once at the viewfinder's full size, and
          // the growing portal reveals it, rather than resizing and re-cropping the feed every frame.
          .thenIf(fromVerticalBar) { Modifier.revealedAt(portalGeometry.expandedFrame) }
          .fillMaxSize()
          .graphicsLayer {
            alpha = alphas().scanner
          }
      ) {
        // Keep the camera feed up while the portal closes so it fades out as it shrinks back into
        // the Dynamic Island, mirroring the open. Dropping it leaves a solid black portal, which
        // disappears against the black scrim and dark theme background.
        val cameraModel = portalCameraModel(
          isClosing = isClosing,
          scannerShown = scannerShown,
          scannerModel = scannerModel,
          retainedModel = widgetsModel
        )
        if (cameraModel != null) {
          // The camera access alert is a separate window that the portal's fade, clip and tap
          // blocker don't reach, so drop it as soon as the portal starts closing.
          NativeQrCodeScanner(model = cameraModel, showPermissionPrompts = !isClosing)
        }
      }
      PortalScanPrompt(
        modifier = Modifier.align(Alignment.Center),
        shown = !fromVerticalBar,
        alpha = { alphas().prompt }
      )
    }

    if (isDarkTheme) {
      DynamicIslandPortalRing(
        portalFrame = portalFrame,
        progress = { alphas().ringProgress },
        alpha = { if (crossfades) animationProgress() else ringAlpha.value * alphas().portal }
      )
    }

    if (widgetsModel != null && scannerShown) {
      // The shared widgets position the reticle label for the full-screen viewfinder, which would
      // land in the middle of the recipient form. Anchor it below the portal instead.
      widgetsModel.reticleLabel?.let { reticleLabel ->
        Label(
          modifier = Modifier
            .align(Alignment.TopCenter)
            .offset {
              // Centered under the portal, which sits clear of a side status bar.
              val frame = portalFrame()
              IntOffset(
                x = (frame.x + frame.width / 2 - maxWidth / 2).roundToPx(),
                y = (frame.y + frame.height + dynamicIslandPortalReticleLabelSpacing).roundToPx()
              )
            }
            .graphicsLayer {
              alpha = alphas().scanner
            },
          text = reticleLabel,
          style =
            WalletTheme.labelStyle(
              type = LabelType.Body2Bold,
              textColor = WalletTheme.colors.translucentForeground,
              treatment = Unspecified
            )
        )
      }
      val widgetsWithoutLabel = remember(widgetsModel) { widgetsModel.copy(reticleLabel = null) }
      QrCodeScanWidgets(
        // The screen container consumes the system bar insets, so pad with the raw insets instead.
        modifier = Modifier
          .padding(top = statusBarTopPadding, bottom = navigationBarBottomPadding)
          .thenIf(fromVerticalBar) {
            Modifier.alignedWithAnchor(anchorInPortal, maxWidth = maxWidth, sideInsets = sideInsets)
          }
          .graphicsLayer {
            alpha = alphas().scanner
          }
          // The tap blocker below only stops pointer input, so also hide the fading actions from
          // accessibility services while the portal closes.
          .then(if (isClosing) Modifier.clearAndSetSemantics {} else Modifier),
        model = widgetsWithoutLabel,
        scannerToolbarAlpha = portalScannerToolbarAlpha(fromVerticalBar, verticalBarHost),
        applySystemBarsPadding = false
      )
    }

    if (isClosing) {
      // Swallow taps on the fading action buttons while the portal closes.
      Box(
        modifier = Modifier
          .fillMaxSize()
          .clickable(
            indication = null,
            interactionSource = remember { MutableInteractionSource() },
            onClick = {}
          )
      )
    }
  }
}

/** Lays this out at [frame], as it is at each point in the portal's animation. */
private fun Modifier.framedAt(frame: () -> PortalFrame): Modifier =
  layout { measurable, _ ->
    val current = frame()
    val width = current.width.roundToPx().coerceAtLeast(0)
    val height = current.height.roundToPx().coerceAtLeast(0)
    val placeable = measurable.measure(Constraints.fixed(width, height))
    layout(width, height) {
      placeable.place(current.x.roundToPx(), current.y.roundToPx())
    }
  }

/**
 * Lays this out at [expanded]'s size, centered in the portal however big it has grown, so the
 * portal reveals it as it grows instead of resizing it.
 */
private fun Modifier.revealedAt(expanded: PortalFrame): Modifier =
  layout { measurable, constraints ->
    val width = expanded.width.roundToPx().coerceAtLeast(0)
    val height = expanded.height.roundToPx().coerceAtLeast(0)
    val placeable = measurable.measure(Constraints.fixed(width, height))
    layout(constraints.maxWidth, constraints.maxHeight) {
      placeable.place(
        x = (constraints.maxWidth - width) / 2,
        y = (constraints.maxHeight - height) / 2
      )
    }
  }

/**
 * The portal leaves out the scanner's own close button: the Dynamic Island portal never had one,
 * and out of the vertical bar, the bar's close button closes the scanner. If the bar goes away
 * while the scanner is still open, the scanner's close button comes back so it can still be closed.
 */
private fun portalScannerToolbarAlpha(
  fromVerticalBar: Boolean,
  verticalBarHost: VerticalBarHost?,
): Float = if (fromVerticalBar && verticalBarHost?.isAvailable != true) 1f else 0f

/**
 * Out of the iPhone Duo's vertical bar: the bar's scan button collapses into the button above it,
 * which becomes the scanner's close button, as the portal starts to open. It comes back out once
 * the portal has shrunk away into the close button, as the recipient screen takes the bar back.
 * The bar also dims itself in step with the scrim over the app, which stops beside it.
 */
@Composable
private fun VerticalBarPortalChrome(
  enabled: Boolean,
  progress: () -> Float,
  onClose: () -> Unit,
) {
  if (!enabled) return
  showInVerticalBar(
    VerticalBarModel(
      leading = VerticalBarItem(
        id = VERTICAL_BAR_CLOSE_ID,
        title = "Close",
        icon = Icon.X,
        onClick = onClose
      )
    )
  )
  val verticalBarHost = LocalVerticalBarHost.current ?: return
  // Follow the animation outside composition, so the bar isn't rebuilt and republished every frame.
  val currentProgress = rememberUpdatedState(progress)
  LaunchedEffect(verticalBarHost) {
    snapshotFlow { qrCodeScanScrimColor.alpha * currentProgress.value().coerceIn(0f, 1f) }
      .collect { verticalBarHost.onScrimChanged(it) }
  }
  DisposableEffect(verticalBarHost) {
    onDispose { verticalBarHost.onScrimChanged(0f) }
  }
}

/**
 * Out of the vertical bar, the recipient screen's own controls give up the bar to the scanner's
 * close button until the scanner has gone, and its address field reports where it is so the
 * viewfinder can open over it.
 */
@Composable
private fun PortalContentLocals(
  fromVerticalBar: Boolean,
  onAnchorPositioned: (Rect) -> Unit,
  content: @Composable () -> Unit,
) {
  CompositionLocalProvider(
    LocalIsCoveredBySheet provides (fromVerticalBar || LocalIsCoveredBySheet.current),
    LocalQrScannerAnchor provides if (fromVerticalBar) onAnchorPositioned else LocalQrScannerAnchor.current,
    content = content
  )
}

/**
 * The prompt inside the Dynamic Island portal, at [alpha]. Out of the bar ([shown] false), the
 * caption below the viewfinder is the only prompt, so it's left out rather than hidden, which
 * would keep it for VoiceOver.
 */
@Composable
private fun PortalScanPrompt(
  shown: Boolean,
  alpha: () -> Float,
  modifier: Modifier = Modifier,
) {
  if (!shown) return
  Label(
    modifier = modifier.graphicsLayer { this.alpha = alpha() },
    text = DYNAMIC_ISLAND_SCAN_PROMPT,
    style =
      WalletTheme.labelStyle(
        type = LabelType.Body2Bold,
        textColor = WalletTheme.colors.translucentForeground,
        treatment = Unspecified
      )
  )
}

/** Where a vertical bar portal grows out of and opens over, as the bar and recipient screen report. */
private class VerticalBarPortalState {
  /**
   * Where the bar was tapped, read as each animation starts: the portal grows out of the scan
   * button that was tapped, and shrinks into the spot the close button was.
   */
  var tapInRoot by mutableStateOf<VerticalBarTapPoint?>(null)

  /** Whether [tapInRoot] is where the portal shrinks into as it closes, else where it grew out of. */
  var shrinksIntoTap by mutableStateOf(false)

  /**
   * Reads where the bar was just tapped, as an animation starts. Closing before the portal has
   * finished opening keeps the scan button it grew out of, so it shrinks back into that from
   * wherever it got to rather than jumping to the close button.
   */
  fun readTap(
    verticalBarHost: VerticalBarHost?,
    isClosing: Boolean,
    openProgress: Float,
  ) {
    if (isClosing && openProgress < 1f) return
    tapInRoot = verticalBarHost?.lastTap?.invoke()
    shrinksIntoTap = isClosing
  }

  /** Where the recipient screen's address field is, in px from the root: the viewfinder opens over it. */
  var anchorInRoot by mutableStateOf<Rect?>(null)

  /**
   * The address field in dp from the portal, at [portalOriginInRoot] (px from the root). On the
   * unfolded iPhone Duo it sits in the right pane, as wide as the Continue button below it.
   */
  fun anchorInPortal(
    density: Density,
    portalOriginInRoot: Offset,
  ): DpRect? = anchorInRoot?.toDpRect(density, from = portalOriginInRoot)
}

private fun hidesStatusBar(
  origin: QrScannerPortalOrigin,
  isClosing: Boolean,
): Boolean = origin == QrScannerPortalOrigin.DynamicIsland && !isClosing

/** The status bar's top and the navigation bar's bottom insets, for laying out a QR scanner portal. */
internal data class PortalSystemBarPadding(
  val top: Dp,
  val bottom: Dp,
)

/**
 * The system bar insets a QR scanner portal and the screen it opens over lay out with. The Dynamic
 * Island portal hides the status bar while it's open, so it keeps the insets from when it opened.
 * The vertical bar keeps the status bar up, so it follows them, such as when the iPhone Duo folds.
 */
@Composable
internal fun portalSystemBarPadding(origin: QrScannerPortalOrigin): PortalSystemBarPadding {
  val density = LocalDensity.current
  val statusBars = WindowInsets.statusBars
  val navigationBars = WindowInsets.navigationBars
  val current = {
    with(density) {
      PortalSystemBarPadding(
        top = statusBars.getTop(this).toDp(),
        bottom = navigationBars.getBottom(this).toDp()
      )
    }
  }
  val whenOpened = remember(density) { current() }
  return if (origin == QrScannerPortalOrigin.VerticalBarButton) current() else whenOpened
}

@Composable
private fun rememberReducesPortalMotion(fromVerticalBar: Boolean): Boolean =
  remember(fromVerticalBar) { fromVerticalBar && isReduceMotionEnabled() }

/** Out of the vertical bar with [barState], else out of the Dynamic Island. */
@Composable
private fun BoxWithConstraintsScope.rememberPortalGeometry(
  barState: VerticalBarPortalState?,
  portalOriginInRoot: Offset,
  statusBarTopPadding: Dp,
  navigationBarBottomPadding: Dp,
  sideInsets: WindowInsets,
): PortalGeometry {
  if (barState == null) {
    return remember(maxWidth, maxHeight, statusBarTopPadding) {
      DynamicIslandPortalGeometry(
        maxWidth = maxWidth,
        maxHeight = maxHeight,
        statusBarTopPadding = statusBarTopPadding
      )
    }
  }
  val density = LocalDensity.current
  val layoutDirection = LocalLayoutDirection.current
  return VerticalBarPortalGeometry(
    maxWidth = maxWidth,
    maxHeight = maxHeight,
    statusBarTopPadding = statusBarTopPadding,
    navigationBarBottomPadding = navigationBarBottomPadding,
    startInset = with(density) { sideInsets.getLeft(this, layoutDirection).toDp() },
    endInset = with(density) { sideInsets.getRight(this, layoutDirection).toDp() },
    source = barState.tapInRoot?.portalSource(
      density,
      from = portalOriginInRoot,
      shrinksInto = barState.shrinksIntoTap
    ),
    anchor = barState.anchorInPortal(density, portalOriginInRoot)
  )
}

/**
 * Opens or closes the portal: out of the vertical bar with [barState], else out of the Dynamic
 * Island. With Reduce Motion, or no bar button to grow from, it fades in place instead.
 */
private suspend fun animatePortal(
  isClosing: Boolean,
  barState: VerticalBarPortalState?,
  verticalBarHost: VerticalBarHost?,
  reduceMotion: Boolean,
  isDarkTheme: Boolean,
  progress: Animatable<Float, AnimationVector1D>,
  ringAlpha: Animatable<Float, AnimationVector1D>,
) {
  val fromVerticalBar = barState != null
  if (barState != null) {
    barState.readTap(verticalBarHost, isClosing = isClosing, openProgress = progress.value)
    if (!isClosing) {
      // The address field the viewfinder opens over is usually measured already, as the recipient
      // screen was up before the scanner.
      withTimeoutOrNull(VERTICAL_BAR_ANCHOR_TIMEOUT_MILLIS.milliseconds) {
        snapshotFlow { barState.anchorInRoot }.first { it != null }
      }
    }
  }
  val crossfades = reduceMotion || (barState != null && barState.tapInRoot == null)
  // The ring only fades around the island; out of the bar it grows and shrinks with the portal.
  val fadesRing = isDarkTheme && !fromVerticalBar
  when {
    crossfades && isClosing -> {
      progress.animateTo(0f, tween(PORTAL_CROSSFADE_DURATION_MILLIS, easing = LinearEasing))
      ringAlpha.snapTo(0f)
    }
    crossfades -> {
      ringAlpha.snapTo(1f)
      progress.animateTo(1f, tween(PORTAL_CROSSFADE_DURATION_MILLIS, easing = LinearEasing))
    }
    isClosing -> closeDynamicIslandPortal(progress = progress, ringAlpha = ringAlpha, fadesRing = fadesRing)
    else -> openDynamicIslandPortal(
      progress = progress,
      ringAlpha = ringAlpha,
      fadesRing = fadesRing,
      durationMillis = if (fromVerticalBar) VERTICAL_BAR_OPEN_DURATION_MILLIS else DYNAMIC_ISLAND_OPEN_DURATION_MILLIS
    )
  }
}

/** How visible each part of the portal is at a point in its animation. */
private data class PortalAlphas(
  /** The camera feed, caption and action buttons. */
  val scanner: Float,
  /** The portal itself. */
  val portal: Float,
  /** The scan prompt inside the portal. */
  val prompt: Float,
  /** How far the dark theme's ring has closed in on the portal's edge. */
  val ringProgress: Float,
)

private fun portalAlphas(
  progress: Float,
  crossfades: Boolean,
  fromVerticalBar: Boolean,
  isClosing: Boolean,
): PortalAlphas {
  val scanner = portalScannerAlpha(progress, crossfades)
  if (fromVerticalBar) {
    return PortalAlphas(
      scanner = scanner,
      // The portal fades in as it leaves the scan button, so it doesn't show as a solid circle
      // under the bar's glass while the button collapses away above it.
      portal = when {
        crossfades -> progress
        isClosing -> 1f
        else -> (progress / VERTICAL_BAR_PORTAL_FADE_IN_PROGRESS).coerceIn(0f, 1f)
      },
      // The viewfinder reads like the full-screen scanner: just the caption below it.
      prompt = 0f,
      // The ring hugs the portal from the start, so both grow out of nothing rather than from a
      // ring around the island.
      ringProgress = 1f
    )
  }
  // The Dynamic Island's pill shows the prompt as it starts to grow.
  val introLabel = if (crossfades) 0f else introLabelAlpha(progress)
  return PortalAlphas(
    scanner = scanner,
    portal = if (crossfades) progress else 1f,
    prompt = if (isClosing) scanner else maxOf(introLabel, scanner),
    ringProgress = if (crossfades) 1f else progress
  )
}

/** How visible the camera feed, caption and action buttons are at [progress]. */
private fun portalScannerAlpha(
  progress: Float,
  crossfades: Boolean,
): Float = if (crossfades) progress else scannerAlpha(progress)

/** This rect, in px from the root, in dp from [from], also in px from the root. */
private fun Rect.toDpRect(
  density: Density,
  from: Offset,
): DpRect =
  with(density) {
    DpRect(
      left = (left - from.x).toDp(),
      top = (top - from.y).toDp(),
      right = (right - from.x).toDp(),
      bottom = (bottom - from.y).toDp()
    )
  }

/**
 * Where the portal grows out of, as it opens, or shrinks into, as it closes from the close button
 * ([shrinksInto]), in dp from [from] (px from the root). The bar reports points, which are dp on iOS.
 */
private fun VerticalBarTapPoint.portalSource(
  density: Density,
  from: Offset,
  shrinksInto: Boolean,
): PortalSource {
  val originX = with(density) { from.x.toDp() }
  val originY = with(density) { from.y.toDp() }
  return if (shrinksInto) {
    // Shrinks away to nothing at the spot the close button was tapped.
    PortalSource(
      center = DpOffset(position.x.dp - originX, position.y.dp - originY),
      size = 0.dp
    )
  } else {
    // The scan button itself opens into the viewfinder.
    PortalSource(
      center = DpOffset(buttonCenter.x.dp - originX, buttonCenter.y.dp - originY),
      size = buttonSize.dp
    )
  }
}

/**
 * Lines the scanner's caption and action buttons up with the address field, [anchor], and so the
 * Continue button below it: on the unfolded iPhone Duo they stay in the right pane instead of
 * spanning both. The widgets add their own margin, so this leaves that much less on each side.
 * Without the field, keeps them clear of the side status bar.
 */
private fun Modifier.alignedWithAnchor(
  anchor: DpRect?,
  maxWidth: Dp,
  sideInsets: WindowInsets,
): Modifier =
  if (anchor != null) {
    padding(
      start = (anchor.left - qrCodeScanWidgetsMargin).coerceAtLeast(0.dp),
      end = (maxWidth - anchor.right - qrCodeScanWidgetsMargin).coerceAtLeast(0.dp)
    )
  } else {
    windowInsetsPadding(sideInsets)
  }

/**
 * Grows the portal out of the Dynamic Island. In the dark theme, the ring around the island fades in
 * first, and the portal only starts to grow once the ring is fully visible.
 */
private suspend fun openDynamicIslandPortal(
  progress: Animatable<Float, AnimationVector1D>,
  ringAlpha: Animatable<Float, AnimationVector1D>,
  fadesRing: Boolean,
  durationMillis: Int = DYNAMIC_ISLAND_OPEN_DURATION_MILLIS,
) {
  if (fadesRing) {
    ringAlpha.animateTo(
      targetValue = 1f,
      animationSpec = tween(
        durationMillis = DYNAMIC_ISLAND_RING_FADE_DURATION_MILLIS,
        easing = LinearEasing
      )
    )
  } else {
    ringAlpha.snapTo(1f)
  }
  progress.animateTo(
    targetValue = 1f,
    animationSpec = tween(
      durationMillis = durationMillis,
      easing = dynamicIslandEaseInOut
    )
  )
}

/**
 * Shrinks the portal back into the Dynamic Island. In the dark theme, the ring then fades out around
 * the island, so it never fades while it's moving.
 */
private suspend fun closeDynamicIslandPortal(
  progress: Animatable<Float, AnimationVector1D>,
  ringAlpha: Animatable<Float, AnimationVector1D>,
  fadesRing: Boolean,
) {
  progress.animateTo(
    targetValue = 0f,
    animationSpec = tween(
      durationMillis = DYNAMIC_ISLAND_CLOSE_DURATION_MILLIS,
      easing = dynamicIslandEaseInOut
    )
  )
  if (fadesRing) {
    ringAlpha.animateTo(
      targetValue = 0f,
      animationSpec = tween(
        durationMillis = DYNAMIC_ISLAND_RING_FADE_DURATION_MILLIS,
        easing = LinearEasing
      )
    )
  } else {
    ringAlpha.snapTo(0f)
  }
}

/**
 * Outlines the Dynamic Island portal in the dark theme, where the portal, the Dynamic Island and the
 * background are all black and the portal's animation would otherwise have no visible edge. The
 * outline starts as a ring just outside the island, which covers the portal at that size, and
 * closes in on the portal's edge as it expands.
 */
@Composable
private fun DynamicIslandPortalRing(
  portalFrame: () -> PortalFrame,
  progress: () -> Float,
  alpha: () -> Float,
) {
  val ringOutset = { lerp(dynamicIslandPortalRingOutset, 0.dp, progress()) }
  Box(
    modifier = Modifier
      .framedAt {
        val frame = portalFrame()
        val outset = ringOutset()
        frame.copy(
          x = frame.x - outset,
          y = frame.y - outset,
          width = frame.width + outset * 2,
          height = frame.height + outset * 2
        )
      }
      .drawBehind {
        // Drawn as the border modifier would, just inside the bounds.
        val strokeWidth = dynamicIslandPortalBorderWidth.toPx()
        val inset = strokeWidth / 2
        val cornerRadius = (portalFrame().cornerRadius + ringOutset()).toPx() - inset
        drawRoundRect(
          color = dynamicIslandPortalDarkThemeBorderColor.copy(
            alpha = dynamicIslandPortalDarkThemeBorderColor.alpha * alpha()
          ),
          topLeft = Offset(inset, inset),
          size = Size(size.width - strokeWidth, size.height - strokeWidth),
          cornerRadius = CornerRadius(cornerRadius.coerceAtLeast(0f)),
          style = Stroke(width = strokeWidth)
        )
      }
  )
}

/**
 * @param showPermissionPrompts whether to show platform prompts, such as the camera access alert,
 * alongside the camera preview. Turn these off when the scanner only stays up to fade out.
 */
@Composable
internal expect fun NativeQrCodeScanner(
  model: QrCodeScanBodyModel,
  showPermissionPrompts: Boolean = true,
)

@Composable
fun QrCodeScanViewFinder(strokeColor: Color = Color.White) {
  QrCodeScanViewFinderOverlay(strokeColor = strokeColor, fitShorterSide = false)
}

/**
 * Scrim with a rounded square cutout centered in the available space.
 *
 * @param fitShorterSide when true the cutout is sized from the shorter side of the space (for
 * panes that may be wider than tall); when false it is sized from the width, as on phones.
 */
@Composable
private fun QrCodeScanViewFinderOverlay(
  strokeColor: Color,
  fitShorterSide: Boolean,
  margin: Dp = qrCodeViewfinderMargin,
) {
  Box(
    modifier = Modifier
      .fillMaxSize()
      .drawWithCache {
        // At least half the stroke, so a viewfinder at the edge isn't clipped.
        val marginPx = margin.toPx().coerceAtLeast(ViewFinderStrokeWidth.toPx() / 2)
        val viewFinderBaseSize = if (fitShorterSide) size.minDimension else size.width
        val viewFinderWidth = viewFinderBaseSize - marginPx * 2
        val viewFinderLeft =
          if (fitShorterSide) size.width / 2 - viewFinderWidth / 2 else marginPx
        val viewFinderSize = Size(
          width = viewFinderWidth,
          height = viewFinderWidth
        )
        val viewFinderTopLeft = Offset(
          x = viewFinderLeft,
          y = size.height / 2 - viewFinderWidth / 2
        )
        val viewFinderCornerRadius = CornerRadius(qrCodeViewfinderBorderRadius.toPx())
        val viewFinderBorderStroke = Stroke(width = ViewFinderStrokeWidth.toPx())
        onDrawBehind {
          with(drawContext.canvas.nativeCanvas) {
            val checkPoint = saveLayer(null, null)
            drawRect(qrCodeScanScrimColor)
            drawRoundRect(
              color = Color.Transparent,
              blendMode = BlendMode.Clear,
              cornerRadius = viewFinderCornerRadius,
              size = viewFinderSize,
              topLeft = viewFinderTopLeft
            )
            restoreToCount(checkPoint)
          }

          drawRoundRect(
            color = strokeColor,
            style = viewFinderBorderStroke,
            cornerRadius = viewFinderCornerRadius,
            size = viewFinderSize,
            topLeft = viewFinderTopLeft
          )
        }
      }
  )
}

@Composable
fun QrCodeScanWidgets(
  modifier: Modifier = Modifier,
  model: QrCodeScanBodyModel,
  scannerToolbarAlpha: Float = 1f,
  applySystemBarsPadding: Boolean = true,
) {
  BoxWithConstraints(
    modifier =
      modifier
        .fillMaxSize()
        .let { baseModifier ->
          if (applySystemBarsPadding) {
            baseModifier.systemBarsPadding()
          } else {
            baseModifier
          }
        }
        .padding(qrCodeScanWidgetsMargin)
  ) {
    if (scannerToolbarAlpha > 0f) {
      Toolbar(
        modifier =
          Modifier
            .alpha(scannerToolbarAlpha)
            .background(color = Color.Transparent)
            .align(Alignment.TopCenter),
        designSystemChromeBackgroundColor = Color.Transparent,
        showDesignSystemBottomGradient = false,
        leadingContent = {
          QrCodeScanCloseAccessory(onClose = model.onClose)
        },
        middleContent =
          model.headline?.let { headline ->
            {
              Label(
                text = headline,
                style =
                  WalletTheme.labelStyle(
                    type = LabelType.Title2,
                    textColor = WalletTheme.colors.translucentForeground,
                    treatment = Unspecified
                  )
              )
            }
          }
      )
    }
    model.reticleLabel?.let { caption ->
      Label(
        // adjust label to lower text below view finder
        modifier =
          Modifier
            .align(Alignment.Center)
            .padding(top = maxWidth),
        text = caption,
        style =
          WalletTheme.labelStyle(
            type = LabelType.Body2Bold,
            textColor = WalletTheme.colors.translucentForeground,
            treatment = Unspecified
          )
      )
    }

    if (model.showActionButtons) {
      Column(
        modifier =
          Modifier
            .align(Alignment.BottomCenter)
      ) {
        OrderedButtonPair(
          primary = model.primaryButton,
          secondary = model.secondaryButton,
          spacing = 16.dp,
          renderButton = {
            build.wallet.ui.components.button.Button(
              qrCodeActionButtonModel(buttonModel = it)
            )
          }
        )
      }
    }
  }
}

/** Translucent circular close button shown over the camera preview. */
@Composable
private fun QrCodeScanCloseAccessory(onClose: () -> Unit) {
  ToolbarAccessory(
    model =
      ToolbarAccessoryModel.IconAccessory(
        model =
          IconButtonModel(
            iconModel =
              IconModel(
                icon = Icon.X,
                iconSize = IconSize.Accessory,
                iconTint = IconTint.OnTranslucent,
                iconBackgroundType =
                  IconBackgroundType.Circle(
                    circleSize = IconSize.Regular,
                    color = IconBackgroundType.Circle.CircleColor.TranslucentBlack
                  )
              ),
            onClick = StandardClick(onClose),
            testTag = "toolbar-close"
          )
      )
  )
}

private fun lerp(
  start: Dp,
  stop: Dp,
  fraction: Float,
): Dp {
  return start + (stop - start) * fraction
}

/** Where the portal is as it grows, from its origin at 0 to the full scanner at 1. */
private interface PortalGeometry {
  /** Whether there's an origin to grow from; otherwise the portal fades in place. */
  val canGrow: Boolean get() = true

  /** Whether the portal fades in place rather than grows: with Reduce Motion, or nowhere to grow from. */
  fun crossfades(reduceMotion: Boolean): Boolean = reduceMotion || !canGrow
  val expandedFrame: PortalFrame get() = frameAt(1f)

  fun frameAt(progress: Float): PortalFrame
}

private data class DynamicIslandPortalGeometry(
  val maxWidth: Dp,
  val maxHeight: Dp,
  val statusBarTopPadding: Dp,
) : PortalGeometry {
  val topOffset =
    dynamicIslandFallbackTopMargin +
      (statusBarTopPadding - dynamicIslandReferenceSafeAreaTop).coerceAtLeast(0.dp)
  private val maxPortalHeight =
    (maxHeight - topOffset - dynamicIslandPortalEdgeMargin)
      .coerceAtLeast(dynamicIslandIntroHeight)
  private val expandedPortalSize =
    (maxWidth - dynamicIslandPortalEdgeMargin * 2)
      .coerceAtMost(maxPortalHeight)
  private val startOffset = (maxWidth - dynamicIslandIntroWidth) / 2

  override fun frameAt(progress: Float): PortalFrame {
    // The portal grows from the physical Dynamic Island pill into a square scanner surface.
    // Values derived from screen size and safe area are cached in this geometry object; only the
    // frame interpolation below changes during animation frames.
    return PortalFrame(
      x = lerp(startOffset, dynamicIslandPortalEdgeMargin, progress),
      y = topOffset,
      width = lerp(dynamicIslandIntroWidth, expandedPortalSize, progress),
      height = lerp(dynamicIslandIntroHeight, expandedPortalSize, progress),
      cornerRadius = lerp(
        dynamicIslandIntroHeight / 2,
        dynamicIslandPortalBorderRadius,
        progress
      )
    )
  }
}

/**
 * Grows the portal out of [source], the vertical bar's scan button as it opens (or nothing at the
 * spot its close button was tapped, as it closes), into a viewfinder over the recipient screen's
 * address field, [anchor]:
 * as wide as the field and from its top, as square as the room above the caption and action
 * buttons allows. It travels along a curve rather than straight out of the bar.
 *
 * Without the field, it opens as a square at the top of the screen, beside the bar.
 */
private data class VerticalBarPortalGeometry(
  val maxWidth: Dp,
  val maxHeight: Dp,
  val statusBarTopPadding: Dp,
  val navigationBarBottomPadding: Dp,
  val startInset: Dp,
  val endInset: Dp,
  val source: PortalSource?,
  val anchor: DpRect?,
) : PortalGeometry {
  private val expanded: PortalFrame = run {
    val left: Dp
    val top: Dp
    val width: Dp
    if (anchor != null) {
      left = anchor.left
      top = anchor.top
      width = anchor.right - anchor.left
    } else {
      val contentWidth = maxWidth - startInset - endInset
      width = contentWidth - dynamicIslandPortalEdgeMargin * 2
      left = startInset + dynamicIslandPortalEdgeMargin
      top = statusBarTopPadding + dynamicIslandPortalEdgeMargin
    }
    val roomBelow = maxHeight - top - navigationBarBottomPadding - verticalBarPortalBottomReserve
    PortalFrame(
      x = left,
      y = top,
      width = width,
      height = minOf(width, roomBelow).coerceAtLeast(0.dp),
      cornerRadius = dynamicIslandPortalBorderRadius
    )
  }

  override val canGrow: Boolean get() = source != null
  override val expandedFrame: PortalFrame get() = expanded

  override fun frameAt(progress: Float): PortalFrame {
    val start = source ?: return expanded
    val tapPosition = start.center
    // It grows down ahead of across, out of the bar, so the corners sweep out along a curve, as the
    // system's menus do, rather than in a straight line. Closing plays it backward, across ahead of
    // up. The sides stay close enough in step that it never turns into a sliver.
    val t = progress.coerceIn(0f, 1f)
    val bow = VERTICAL_BAR_PORTAL_SWEEP * t * (1 - t)
    val lead = t + bow
    val lag = t - bow
    val width = lerp(start.size, expanded.width, lag)
    val height = lerp(start.size, expanded.height, lead)
    // The center travels along a quadratic Bézier curve from the source to the viewfinder's center,
    // bowed upward: out of the bar, over, and down into place.
    val endX = expanded.x + expanded.width / 2
    val endY = expanded.y + expanded.height / 2
    val distance = hypot((endX - tapPosition.x).value, (endY - tapPosition.y).value)
    val controlX = (tapPosition.x + endX) / 2
    val controlY = minOf(tapPosition.y, endY) - (distance * VERTICAL_BAR_PORTAL_CURVE_BOW).dp
    val centerX = bezier(tapPosition.x, controlX, endX, t)
    val centerY = bezier(tapPosition.y, controlY, endY, t)
    return PortalFrame(
      x = centerX - width / 2,
      y = centerY - height / 2,
      width = width,
      height = height,
      // Round like the bar's button while small, then like the viewfinder.
      cornerRadius = minOf(expanded.cornerRadius, minOf(width, height) / 2)
    )
  }
}

/** Where a vertical bar portal grows out of or shrinks into: a circle [size] across at [center]. */
private data class PortalSource(
  val center: DpOffset,
  val size: Dp,
)

private fun bezier(
  start: Dp,
  control: Dp,
  end: Dp,
  t: Float,
): Dp = start * ((1 - t) * (1 - t)) + control * (2 * (1 - t) * t) + end * (t * t)

private data class PortalFrame(
  val x: Dp,
  val y: Dp,
  val width: Dp,
  val height: Dp,
  val cornerRadius: Dp,
)

/**
 * The model to run the camera with: the live scanner model while the portal is open, then the last
 * one while the portal closes, until the camera has faded out.
 */
private fun portalCameraModel(
  isClosing: Boolean,
  scannerShown: Boolean,
  scannerModel: QrCodeScanBodyModel?,
  retainedModel: QrCodeScanBodyModel?,
): QrCodeScanBodyModel? {
  return when {
    !isClosing -> scannerModel
    scannerShown -> retainedModel
    else -> null
  }
}

private fun scannerAlpha(progress: Float): Float {
  return ((progress - DYNAMIC_ISLAND_SCANNER_FADE_START_PROGRESS) /
    (1f - DYNAMIC_ISLAND_SCANNER_FADE_START_PROGRESS)).coerceIn(0f, 1f)
}

private fun introLabelAlpha(progress: Float): Float {
  return (1f - (progress / DYNAMIC_ISLAND_INTRO_LABEL_FADE_END_PROGRESS))
    .coerceIn(0f, 1f)
}

private fun qrCodeActionButtonModel(buttonModel: ButtonModel): ButtonModel {
  return if (buttonModel.treatment == ButtonModel.Treatment.Translucent) {
    buttonModel.copy(treatment = ButtonModel.Treatment.Secondary)
  } else {
    buttonModel
  }
}
