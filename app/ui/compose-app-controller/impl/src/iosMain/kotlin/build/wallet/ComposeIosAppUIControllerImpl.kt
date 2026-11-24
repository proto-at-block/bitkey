package build.wallet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.window.ComposeUIViewController
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.platform.device.DeviceInfoProvider
import build.wallet.platform.haptics.Haptics
import build.wallet.platform.sensor.Accelerometer
import build.wallet.statemachine.root.AppUiStateMachine
import build.wallet.ui.app.App
import build.wallet.ui.app.LocalVerticalBarHost
import build.wallet.ui.app.VerticalBarToolbar
import build.wallet.ui.app.VerticalBarHost
import build.wallet.ui.app.VerticalBarContent
import build.wallet.ui.app.VerticalBarEntry
import build.wallet.ui.app.VerticalBarTapPoint
import build.wallet.ui.components.toolbar.LocalVerticalBarTakesToolbar
import build.wallet.ui.components.toolbar.LocalVerticalBarToolbar
import build.wallet.ui.theme.Theme
import build.wallet.ui.theme.ThemePreference
import build.wallet.ui.theme.ThemePreferenceService
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import platform.Foundation.NSData
import platform.Foundation.create
import platform.UIKit.UIColor
import platform.UIKit.UIImage
import platform.UIKit.UIImageRenderingMode
import platform.UIKit.UIScreen
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIViewController

@BitkeyInject(ActivityScope::class)
class ComposeIosAppUIControllerImpl(
  private val appUiStateMachine: AppUiStateMachine,
  private val deviceInfoProvider: DeviceInfoProvider,
  private val accelerometer: Accelerometer,
  private val themePreferenceService: ThemePreferenceService,
  private val haptics: Haptics,
) : ComposeIosAppUIController {
  override var onVerticalBarChanged: ((VerticalBarSpec?) -> Unit)? = null

  private val verticalBarImages = VerticalBarImages()

  private val verticalBarHost = VerticalBarHost { content ->
    onVerticalBarChanged?.invoke(content?.toSpec(verticalBarImages))
  }

  override var isVerticalBarAvailable: Boolean
    get() = verticalBarHost.isAvailable
    set(value) {
      verticalBarHost.isAvailable = value
    }

  override var verticalBarTap: (() -> VerticalBarTap?)? = null
    set(value) {
      field = value
      verticalBarHost.lastTap = {
        value?.invoke()?.let { tap ->
          VerticalBarTapPoint(
            position = Offset(tap.x.toFloat(), tap.y.toFloat()),
            buttonCenter = Offset(tap.buttonX.toFloat(), tap.buttonY.toFloat()),
            buttonSize = tap.buttonSize.toFloat()
          )
        }
      }
    }

  override var onVerticalBarScrimChanged: ((Double) -> Unit)? = null
    set(value) {
      field = value
      verticalBarHost.onScrimChanged = { alpha -> value?.invoke(alpha.toDouble()) }
    }

  @OptIn(ExperimentalForeignApi::class)
  override val viewController: UIViewController = ComposeUIViewController {
    // The state machines run inside the vertical bar's providers too: Send reads whether the bar
    // is up to pick how its QR scanner opens.
    CompositionLocalProvider(
      LocalVerticalBarHost provides verticalBarHost,
      LocalVerticalBarToolbar provides VerticalBarToolbar,
      LocalVerticalBarTakesToolbar provides verticalBarHost.isAvailable
    ) {
      AppContent()
    }
  }.also {
    // We set the background color to black to avoid white flashes on black screens
    // (nfc, onboarding, etc.) throughout the app.
    it.view.backgroundColor = UIColor.blackColor
  }

  @Composable
  private fun AppContent() {
    val model = appUiStateMachine.model(Unit)
    val deviceInfo = remember { deviceInfoProvider.getDeviceInfo() }

    // Observe theme preference to apply override to view controller
    // This ensures native iOS components (alerts, pickers, etc.) respect the app's theme
    val themePreference by remember { themePreferenceService.themePreference() }
      .collectAsState(initial = ThemePreference.System)

    LaunchedEffect(themePreference) {
      val style = when (val pref = themePreference) {
        // When System is selected, don't override - let iOS handle it automatically
        is ThemePreference.System -> UIUserInterfaceStyle.UIUserInterfaceStyleUnspecified
        is ThemePreference.Manual -> when (pref.value) {
          Theme.LIGHT -> UIUserInterfaceStyle.UIUserInterfaceStyleLight
          Theme.DARK -> UIUserInterfaceStyle.UIUserInterfaceStyleDark
        }
      }
      // Overrides only flow down to children, and native UI such as the share sheet reads the
      // root's, so apply it to the containers hosting this one too (the vertical bar host).
      generateSequence(viewController) { it.parentViewController }
        .forEach { it.overrideUserInterfaceStyle = style }
    }

    App(
      model = model,
      deviceInfo = deviceInfo,
      accelerometer = accelerometer,
      themePreferenceService = themePreferenceService,
      haptics = haptics
    )
    // Compose Multiplatform 1.11 leaves the first popup layer created after the window resizes
    // without a size, so after folding or unfolding the iPhone Duo the next sheet opens off
    // screen behind its scrim (fixed upstream in JetBrains/compose-multiplatform-core#3557).
    // That happens only when no popup was up through the resize; an empty one that stays up
    // keeps the popup layer attached, so it resizes with the window.
    if (verticalBarHost.isAvailable) {
      Popup(properties = PopupProperties(focusable = false)) {}
    }
  }
}

private fun VerticalBarContent.toSpec(images: VerticalBarImages) =
  VerticalBarSpec(
    tabs = tabs.map { it.toSpec(images) },
    menu = menu?.let { entry ->
      VerticalBarMenuSpec(
        key = entry.menu.id,
        title = entry.menu.title,
        image = images[entry.image, entry.originalColors],
        tint = entry.tint.toUIColor(),
        items = entry.items.map { it.toSpec(images) },
        prominent = entry.menu.prominent,
        iconColor = entry.iconColor.toUIColor(),
        labelColor = entry.labelColor.toUIColor(),
        headerColor = entry.headerColor.toUIColor(),
        circleColor = entry.circleColor.toUIColor(),
        origins = entry.origins.entries.withIndex().associate { (order, origin) ->
          origin.key to VerticalBarMenuOrigin(
            x = origin.value.left.toDouble(),
            y = origin.value.top.toDouble(),
            width = origin.value.width.toDouble(),
            height = origin.value.height.toDouble(),
            order = order
          )
        }
      )
    },
    leading = leading?.toSpec(images),
    trailing = trailing?.toSpec(images),
    actions = actions.map { it.toSpec(images) }
  )

private fun VerticalBarEntry.toSpec(images: VerticalBarImages) =
  VerticalBarItemSpec(
    key = item.id,
    title = item.title,
    image = images[image, originalColors],
    tint = tint.toUIColor(),
    selected = item.selected,
    enabled = item.enabled,
    badgeColor = badgeColor?.toUIColor(),
    onClick = item.onClick
  )

private fun Color.toUIColor(): UIColor =
  UIColor.colorWithRed(
    red = red.toDouble(),
    green = green.toDouble(),
    blue = blue.toDouble(),
    alpha = alpha.toDouble()
  )

/**
 * Converts the drawn icons to template images, or to images that keep their own colors, such as
 * partner logos. Screens republish the bar on every recomposition with the same remembered bitmaps,
 * so each is only converted once, and the platform can tell by identity when an icon hasn't
 * changed.
 */
private class VerticalBarImages {
  private val cache = mutableMapOf<Pair<ImageBitmap, Boolean>, UIImage>()

  @OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
  operator fun get(
    bitmap: ImageBitmap,
    originalColors: Boolean = false,
  ): UIImage =
    cache.getOrPut(bitmap to originalColors) {
      if (cache.size >= MAX_CACHED_IMAGES) cache.clear()
      val png = Image.makeFromBitmap(bitmap.asSkiaBitmap())
        .encodeToData(EncodedImageFormat.PNG)
        ?.bytes
        ?: ByteArray(0)
      val data = png.usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = png.size.toULong())
      }
      val scale = UIScreen.mainScreen.scale
      (UIImage.imageWithData(data, scale = scale) ?: UIImage())
        .imageWithRenderingMode(
          if (originalColors) {
            UIImageRenderingMode.UIImageRenderingModeAlwaysOriginal
          } else {
            UIImageRenderingMode.UIImageRenderingModeAlwaysTemplate
          }
        )
    }

  private companion object {
    const val MAX_CACHED_IMAGES = 32
  }
}
