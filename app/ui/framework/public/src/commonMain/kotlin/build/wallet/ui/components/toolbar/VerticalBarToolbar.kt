package build.wallet.ui.components.toolbar

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import build.wallet.ui.components.layout.LocalHasSideStatusBar
import build.wallet.ui.model.icon.IconButtonModel
import build.wallet.ui.model.icon.IconImage
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.model.toolbar.ToolbarTitleModel

/**
 * Moves a toolbar's icon buttons into the system's vertical bar, the strip beside the app that
 * holds the status bar on the iPhone Duo. Called with the toolbar's leading and trailing buttons
 * (either may be null) while the toolbar is composed; returns whether the bar shows them, so the
 * toolbar leaves out its own.
 *
 * Null where the platform has no vertical bar (Android, JVM).
 */
@Suppress("CompositionLocalAllowlist")
val LocalVerticalBarToolbar =
  staticCompositionLocalOf<
    (@Composable (leading: IconButtonModel?, trailing: IconButtonModel?) -> Boolean)?
  > { null }

/**
 * Whether the system shows a vertical bar that [LocalVerticalBarToolbar] moves toolbar buttons
 * into. Reading it shows nothing in the bar, so layouts can size themselves for where the buttons
 * end up.
 */
@Suppress("CompositionLocalAllowlist")
val LocalVerticalBarTakesToolbar = compositionLocalOf { false }

/**
 * Whether [model]'s toolbar row is left empty beside the folded iPhone Duo's vertical bar: all its
 * buttons move into the bar, and it has no inline title. Folded, the window still reserves its top
 * inset, so an empty row is only space above the content, and toolbars leave it out. Unfolded,
 * with the status bar only beside the app, the row keeps content level with the clock in the bar,
 * so it stays.
 */
@Composable
fun toolbarRowInVerticalBar(model: ToolbarModel?): Boolean {
  if (!LocalVerticalBarTakesToolbar.current || LocalHasSideStatusBar.current) return false
  if (model?.title is ToolbarTitleModel.Inline) return false
  return listOfNotNull(model?.leadingAccessory, model?.trailingAccessory)
    .all { it.verticalBarButton() != null }
}

/**
 * Shows [model]'s icon buttons, such as back, close and help, in the vertical bar where the
 * system shows one. Returns whether it did; pass the result to [ToolbarAccessory] so the toolbar
 * leaves those buttons out.
 */
@Composable
fun showToolbarInVerticalBar(model: ToolbarModel): Boolean {
  val show = LocalVerticalBarToolbar.current ?: return false
  val leading = model.leadingAccessory?.verticalBarButton()
  val trailing = model.trailingAccessory?.verticalBarButton()
  if (leading == null && trailing == null) return false
  return show(leading, trailing)
}

/**
 * The button the vertical bar shows in place of this accessory, or null for accessories that stay
 * in the toolbar: text buttons, and fully transparent placeholders a screen uses to hide its
 * buttons while keeping the toolbar's layout (as Send does while its QR scanner is up).
 */
fun ToolbarAccessoryModel.verticalBarButton(): IconButtonModel? =
  (this as? IconAccessory)?.model?.takeIf {
    it.iconModel.iconImage is IconImage.LocalImage && it.iconModel.iconOpacity != 0f
  }
