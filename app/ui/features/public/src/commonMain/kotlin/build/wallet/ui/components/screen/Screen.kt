package build.wallet.ui.components.screen

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import bitkey.ui.screens.securityhub.SecurityHubBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.ScreenPresentationStyle
import build.wallet.statemachine.core.SheetModel
import build.wallet.statemachine.core.SystemUIModel
import build.wallet.statemachine.moneyhome.MoneyHomeBodyModel
import build.wallet.ui.app.effectiveTheme
import build.wallet.ui.components.alertdialog.AlertDialog
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.bottomBar
import build.wallet.ui.components.layout.layoutWidthClassFor
import build.wallet.ui.components.sheet.Sheet
import build.wallet.ui.components.status.backgroundColor
import build.wallet.ui.components.system.SystemUI
import build.wallet.ui.components.toast.Toast
import build.wallet.ui.compose.getScreenSize
import build.wallet.ui.compose.gestures.onTwoFingerDoubleTap
import build.wallet.ui.compose.thenIf
import build.wallet.ui.model.alert.AlertModel
import build.wallet.ui.model.render
import build.wallet.ui.model.toast.ToastModel
import build.wallet.ui.theme.LocalTheme
import build.wallet.ui.theme.WalletTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Defines UI scaffold layout for any screen in the app. Data and style rendered on the screen is
 * defined by its [model].
 */
@Composable
fun Screen(
  modifier: Modifier = Modifier,
  model: ScreenModel,
) {
  val appTheme = LocalTheme.current
  val screenTheme = effectiveTheme(appTheme = appTheme, screenThemePreference = model.themePreference)

  CompositionLocalProvider(LocalTheme provides screenTheme) {
    WalletTheme {
      ScreenTheme(
        model.body,
        model.presentationStyle,
        hasStatusBanner = model.statusBannerModel != null
      ) { style ->
        val density = LocalDensity.current

        val statusBannerModel by produceState(model.statusBannerModel, model) {
          value = model.statusBannerModel ?: value
        }

        val statusBannerVisible = remember(model.statusBannerModel) {
          model.statusBannerModel != null
        }

        val systemStatusBarHeightPx = with(density) {
          WindowInsets.statusBars.getTop(this)
        }
        val shouldReserveStatusBarInset = remember(model.body, model.presentationStyle, statusBannerVisible, style) {
          shouldReserveStatusBarInset(
            body = model.body,
            presentationStyle = model.presentationStyle,
            statusBannerVisible = statusBannerVisible,
            addSystemBarsPadding = style.addSystemBarsPadding
          )
        }

        val statusBannerAlpha by animateFloatAsState(
          targetValue = statusBannerAlpha(statusBannerVisible),
          label = "status-banner-alpha"
        )

        val borderRadius by animateDpAsState(
          targetValue = statusBannerBorderRadius(
            statusBannerVisible = statusBannerVisible
          ),
          label = "status-banner-border-radius",
          animationSpec = tween(
            durationMillis = 300
          )
        )

        // Keeps content clear of a side status bar when the card runs under it. Otherwise the
        // insets are already consumed, so this is nothing.
        val contentClearOfSideStatusBar = Modifier.thenIf(extendsCardUnderSideStatusBar(model.body)) {
          Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
        }
        // On expanded windows (the unfolded iPhone Duo), the banner's text centers on the whole
        // screen. Otherwise it centers beside a side status bar, like the content below it.
        val isExpandedWindow = layoutWidthClassFor(getScreenSize().width) == LayoutWidthClass.Expanded
        val bannerClearOfSideStatusBar =
          if (extendsCardUnderSideStatusBar(model.body) && isExpandedWindow) {
            evenlyClearOfSideStatusBar()
          } else {
            contentClearOfSideStatusBar
          }

        val backgroundColor by animateColorAsState(
          targetValue =
            model.statusBannerModel?.backgroundColor() ?: WalletTheme.colors.background,
          label = "screen-background-color",
          animationSpec = screenBackgroundAnimationSpec(statusBannerVisible)
        )

        // Animated values are read in draw-phase lambdas so banner transitions don't recompose
        // the screen on every frame.
        Column(
          modifier = modifier.drawBehind { drawRect(color = backgroundColor) },
          verticalArrangement = Arrangement.Top
        ) {
          Box(
            modifier = Modifier
              .background(color = style.statusBarColor)
              .thenIf(statusBannerVisible.not()) {
                Modifier.graphicsLayer { alpha = statusBannerAlpha }
              }
              // fill width first to prevent horizontal size animation
              .fillMaxWidth()
              .animateContentSize()
              .thenIf(shouldReserveStatusBarInset) {
                Modifier.heightIn(
                  min = with(density) { systemStatusBarHeightPx.toDp() }
                )
              }
              .height(statusBannerHeight(statusBannerVisible)),
            contentAlignment = Alignment.TopCenter
          ) {
            statusBannerModel?.render(
              modifier = Modifier
                // The banner's color runs under a side status bar too, while its text keeps clear.
                .thenIf(extendsCardUnderSideStatusBar(model.body)) {
                  Modifier.background(backgroundColor)
                }
                .then(bannerClearOfSideStatusBar)
                // unbounded to avoid immediate height change to zero
                .wrapContentHeight(Alignment.Top, unbounded = true)
            )
          }

          val timeoutToastModel by rememberTimeoutToastModel(model.toastModel)

          val bottomBarInsets = WindowInsets.bottomBar
          // On expanded windows the toast floats over the screen instead of taking the place of
          // its bottom padding (see Toast), so the padding stays.
          val toastReplacesBottomPadding = !isExpandedWindow
          val addSystemBarsPadding = remember(
            model,
            style,
            timeoutToastModel,
            bottomBarInsets,
            toastReplacesBottomPadding
          ) {
            navigationBarsPaddingModifier(
              addSystemBarsPadding = style.addSystemBarsPadding,
              timeoutToastModel = timeoutToastModel.takeIf { toastReplacesBottomPadding },
              bottomBarInsets = bottomBarInsets
            )
          }
          Screen(
            modifier = Modifier
              .weight(1f)
              .thenIf(!model.body.screenStyle.drawsBehindReservedStatusBar) {
                Modifier.graphicsLayer {
                  shape = RoundedCornerShape(topStart = borderRadius, topEnd = borderRadius)
                  clip = true
                }
              }
              .background(style.screenBackgroundColor)
              .then(addSystemBarsPadding),
            bodyContent = {
              if (extendsCardUnderSideStatusBar(model.body)) {
                // Inside the screen's container rather than on it, so whatever the body draws
                // past its edge, like Getting Started's tiles, isn't cut off at the status bar.
                Box(modifier = Modifier.fillMaxSize().then(contentClearOfSideStatusBar)) {
                  model.body.render()
                }
              } else {
                model.body.render()
              }
            },
            backgroundColor = style.screenBackgroundColor,
            alertModel = model.alertModel,
            toastModel = timeoutToastModel,
            bottomSheetModel = model.bottomSheetModel,
            onTwoFingerDoubleTap = model.onTwoFingerDoubleTap,
            systemUiModel = model.systemUIModel
          )
        }
      }
    }
  }
}

private fun shouldReserveStatusBarInset(
  body: Any,
  presentationStyle: ScreenPresentationStyle,
  statusBannerVisible: Boolean,
  addSystemBarsPadding: Boolean,
): Boolean {
  val isHomeOrSecurityHubRootFullScreen =
    presentationStyle == ScreenPresentationStyle.RootFullScreen &&
      (body is MoneyHomeBodyModel || body is SecurityHubBodyModel)

  return addSystemBarsPadding ||
    // Keep previous behavior for non-root-full-screen presentations.
    (statusBannerVisible && presentationStyle != ScreenPresentationStyle.RootFullScreen) ||
    // For Money Home / Security Hub RootFullScreen, reserve inset only when no banner is
    // visible; banners already handle status bar inset internally.
    (isHomeOrSecurityHubRootFullScreen && statusBannerVisible.not())
}

private fun statusBannerAlpha(statusBannerVisible: Boolean): Float {
  return if (statusBannerVisible) 1f else 0f
}

private fun statusBannerBorderRadius(
  statusBannerVisible: Boolean,
): Dp {
  return if (statusBannerVisible) {
    32.dp
  } else {
    0.dp
  }
}

private fun screenBackgroundAnimationSpec(statusBannerVisible: Boolean) =
  if (statusBannerVisible) {
    tween<Color>(
      durationMillis = 300
    )
  } else {
    tween<Color>(
      durationMillis = 300,
      delayMillis = 300 // Delay the exit animation to allow the status banner to fade out first
    )
  }

private fun statusBannerHeight(statusBannerVisible: Boolean): Dp {
  return if (statusBannerVisible) Dp.Unspecified else 0.dp
}

@Composable
private fun rememberTimeoutToastModel(toastModel: ToastModel?): State<ToastModel?> {
  return produceState(toastModel, toastModel) {
    if (toastModel == null) {
      value = null
      return@produceState
    }
    value = toastModel
    delay(2.5.seconds)
    value = null
  }
}

private fun navigationBarsPaddingModifier(
  addSystemBarsPadding: Boolean,
  timeoutToastModel: ToastModel?,
  bottomBarInsets: WindowInsets,
): Modifier {
  return if (addSystemBarsPadding && timeoutToastModel == null) {
    Modifier.windowInsetsPadding(bottomBarInsets)
  } else {
    Modifier
  }
}

/**
 * Whether a sheet or an alert is up over the screen, for content behind it that waits, like a
 * video that pauses. False again as soon as the sheet starts closing.
 */
@Suppress("CompositionLocalAllowlist")
internal val LocalIsCoveredBySheet = compositionLocalOf { false }

/**
 * Defines UI scaffold layout for any screen in the app. Data and style rendered on the screen is
 * defined by the content used to build a screen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
internal fun Screen(
  modifier: Modifier = Modifier,
  bodyContent: @Composable () -> Unit,
  backgroundColor: Color = WalletTheme.colors.background,
  toastModel: ToastModel? = null,
  alertModel: AlertModel? = null,
  bottomSheetModel: SheetModel? = null,
  systemUiModel: SystemUIModel? = null,
  onTwoFingerDoubleTap: (() -> Unit)? = null,
) {
  val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  var displayedSheetModel by remember { mutableStateOf<SheetModel?>(null) }
  val isExpanded = layoutWidthClassFor(getScreenSize().width) == LayoutWidthClass.Expanded
  // How long a sheet that comes up after a delay has waited so far. Kept so the wait isn't
  // restarted when the sheet's model is rebuilt in the meantime.
  var delayedSheetWaited by remember { mutableStateOf(Duration.ZERO) }
  val isAppOnScreen = rememberIsAppOnScreen()

  LaunchedEffect(bottomSheetModel) {
    if (bottomSheetModel != null) {
      val sheetDelay = bottomSheetModel.delayOnExpandedWindows
      if (displayedSheetModel == null && isExpanded && sheetDelay > Duration.ZERO) {
        // The wait only counts while the app is on screen, since what the screen shows first, like
        // a video, pauses while the app is in the background.
        snapshotFlow { isAppOnScreen.value }
          .mapLatest { isOnScreen ->
            if (isOnScreen) {
              val resumedAt = TimeSource.Monotonic.markNow()
              try {
                delay(sheetDelay - delayedSheetWaited)
              } finally {
                delayedSheetWaited += resumedAt.elapsedNow()
              }
            }
            isOnScreen
          }
          .first { it }
      }
      delayedSheetWaited = Duration.ZERO
      displayedSheetModel = bottomSheetModel
    } else {
      // A sheet that was cancelled while waiting starts its wait over if it's asked for again.
      delayedSheetWaited = Duration.ZERO
      if (displayedSheetModel != null) {
        if (sheetState.isVisible) {
          sheetState.hide()
        }
        displayedSheetModel = null
      }
    }
  }

  CompositionLocalProvider(
    LocalIsCoveredBySheet provides
      (alertModel != null || (bottomSheetModel != null && displayedSheetModel != null))
  ) {
    ScreenContents(
      modifier = modifier,
      bodyContent = bodyContent,
      backgroundColor = backgroundColor,
      onTwoFingerDoubleTap = onTwoFingerDoubleTap
    )
  }

  // Add alert bottom sheet, system UI, toast if any
  alertModel?.let {
    AlertDialog(model = it)
  }

  displayedSheetModel?.let {
    Sheet(
      model = it,
      sheetState = sheetState
    )
  }
  systemUiModel?.let {
    SystemUI(model = it)
  }

  Toast(model = toastModel)
}

/**
 * Keeps content clear of a side status bar by the same amount on both sides, so it centers on the
 * whole screen.
 */
@Composable
private fun evenlyClearOfSideStatusBar(): Modifier {
  val density = LocalDensity.current
  val layoutDirection = LocalLayoutDirection.current
  // Leaves out whatever is already kept clear further up.
  var consumedInsets by remember { mutableStateOf(WindowInsets(0)) }
  val insets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal).exclude(consumedInsets)
  val padding = with(density) {
    maxOf(insets.getLeft(density, layoutDirection), insets.getRight(density, layoutDirection)).toDp()
  }
  return Modifier
    .onConsumedWindowInsetsChanged { consumedInsets = it }
    .padding(horizontal = padding)
}

@Composable
private fun ScreenContents(
  modifier: Modifier = Modifier,
  bodyContent: @Composable () -> Unit,
  backgroundColor: Color = WalletTheme.colors.background,
  onTwoFingerDoubleTap: (() -> Unit)? = null,
) {
  Box(
    modifier = modifier
      .fillMaxSize()
      .background(color = backgroundColor)
      .onTwoFingerDoubleTap {
        onTwoFingerDoubleTap?.invoke()
      }
  ) {
    bodyContent()
  }
}
