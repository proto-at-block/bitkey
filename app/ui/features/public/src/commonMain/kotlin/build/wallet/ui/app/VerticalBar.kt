package build.wallet.ui.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.home.full.HomeTab
import build.wallet.ui.components.icon.rememberLoadedUrlPainter
import build.wallet.ui.components.screen.LocalIsCoveredBySheet
import build.wallet.ui.components.toolbar.LocalVerticalBarToolbar
import build.wallet.ui.components.toolbar.verticalBarButton
import build.wallet.ui.model.icon.IconButtonModel
import build.wallet.ui.model.icon.IconImage
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.painter
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * Controls shown in the system's vertical bar, the strip beside the app that holds the status bar
 * on the iPhone Duo, folded or unfolded.
 *
 * [tabs] are the app's navigation tabs, anchored at the bottom of the bar. [actions] are the
 * screen's own buttons (such as share), above the tabs, and [menu] is a button above those that
 * opens a menu of its actions. [leading] (such as back or close) and [trailing] (such as settings
 * or help) sit at the top of the bar, as in a toolbar.
 */
data class VerticalBarModel(
  val tabs: List<VerticalBarItem> = emptyList(),
  val menu: VerticalBarMenu? = null,
  val leading: VerticalBarItem? = null,
  val trailing: VerticalBarItem? = null,
  val actions: List<VerticalBarItem> = emptyList(),
)

data class VerticalBarItem(
  val id: String,
  val title: String,
  val icon: Icon,
  val selected: Boolean = false,
  val enabled: Boolean = true,
  val badged: Boolean = false,
  /**
   * An image to show in place of [icon], in its own colors, such as a partner's logo. [icon] shows
   * until it loads, and if it can't.
   */
  val imageUrl: String? = null,
  val onClick: () -> Unit,
)

/**
 * A button that opens a menu of [items]. A [prominent] one is filled like a primary button;
 * otherwise it looks like the bar's other buttons. With [imageUrls], it shows the first three of
 * those images in their own colors, in place of [icon], such as the logos of the partners in the
 * menu: the first large, in front, and the others smaller at its upper right. [icon] shows until
 * they load, and if none can.
 */
data class VerticalBarMenu(
  val id: String,
  val title: String,
  val icon: Icon,
  val items: List<VerticalBarItem>,
  val prominent: Boolean = true,
  val imageUrls: List<String> = emptyList(),
  /**
   * Ids of the items [icon]'s left and right halves turn into as the menu opens, as Money Home's
   * up and down arrows become Send and Receive, or null when it doesn't split.
   */
  val splitIcon: Pair<String, String>? = null,
)

/**
 * A [VerticalBarModel] drawn for the platform: icons in the app's own artwork, as images to tint,
 * and the colors the app's own tab bar and buttons use.
 */
data class VerticalBarContent(
  val tabs: List<VerticalBarEntry>,
  val menu: VerticalBarMenuEntry?,
  val leading: VerticalBarEntry?,
  val trailing: VerticalBarEntry?,
  val actions: List<VerticalBarEntry> = emptyList(),
)

data class VerticalBarEntry(
  val item: VerticalBarItem,
  val image: ImageBitmap,
  val tint: Color,
  /** The badge dot's color, when [VerticalBarItem.badged]. */
  val badgeColor: Color?,
  /** Whether [image] keeps its own colors (a loaded [VerticalBarItem.imageUrl]) instead of [tint]. */
  val originalColors: Boolean = false,
)

data class VerticalBarMenuEntry(
  val menu: VerticalBarMenu,
  val image: ImageBitmap,
  /** The button's icon color, or a prominent button's fill, as for a primary button. */
  val tint: Color,
  val items: List<VerticalBarEntry>,
  /** Whether [image] keeps its own colors (loaded [VerticalBarMenu.imageUrls]) instead of [tint]. */
  val originalColors: Boolean = false,
  /** A prominent button's icon color, on its [tint] fill, as for a primary button's. */
  val iconColor: Color,
  /** The menu's item labels. */
  val labelColor: Color,
  /** The menu's header, its title. */
  val headerColor: Color,
  /** The circles behind the menu's item icons, as behind the app's money-movement buttons. */
  val circleColor: Color,
  /**
   * Where in [image] each item (by id) starts as the menu opens, as fractions of its size: a
   * stacked partner logo, front to back, or a half of a [VerticalBarMenu.splitIcon], left then
   * right. Items without one appear.
   */
  val origins: Map<String, Rect> = emptyMap(),
)

/**
 * Hands [VerticalBarContent] to the platform. The screen that published most recently owns the
 * bar: during a transition the incoming screen takes it over before the outgoing one leaves. A
 * screen under an open sheet keeps its controls there, disabled, unless the sheet has its own,
 * which win until the sheet goes away.
 */
class VerticalBarHost(
  private val onContentChanged: (VerticalBarContent?) -> Unit,
) {
  /**
   * Whether the system shows a vertical bar, as the platform reports it. Screens show their
   * controls there only while it does, and keep their own otherwise.
   */
  var isAvailable by mutableStateOf(false)

  /**
   * Where the user just tapped one of the bar's top buttons, or the middle of its leading (else
   * trailing) button when the last touch wasn't on one. Null when the bar has none or the platform
   * can't tell. Read when needed rather than observed, such as as an animation starts.
   */
  var lastTap: () -> VerticalBarTapPoint? = { null }

  /**
   * Dims the bar from 0 (not at all) to 1 (black), to fade it with a scrim over the app. The bar's
   * leading button stays clear, so a screen's close button there stays lit.
   */
  var onScrimChanged: (Float) -> Unit = {}

  private class Owner(
    val key: Any,
    var content: VerticalBarContent,
    var coveredBySheet: Boolean,
  )

  /** Owners in the order they first published, each with its latest content. */
  private val owners = mutableListOf<Owner>()
  private var published: VerticalBarContent? = null

  fun show(
    owner: Any,
    content: VerticalBarContent,
    coveredBySheet: Boolean = false,
  ) {
    // Owners republish on every recomposition, so one already here keeps its place: an outgoing
    // screen recomposing mid-transition doesn't take the bar back.
    val existing = owners.firstOrNull { it.key === owner }
    if (existing != null) {
      existing.content = content
      existing.coveredBySheet = coveredBySheet
    } else {
      owners += Owner(owner, content, coveredBySheet)
    }
    publish()
  }

  fun clear(owner: Any) {
    if (owners.removeAll { it.key === owner }) publish()
  }

  private fun publish() {
    // Covered owners yield by flag rather than by publish order, since folding or unfolding
    // recreates the screen's toolbar after the sheet's.
    val content = (owners.lastOrNull { !it.coveredBySheet } ?: owners.lastOrNull())?.content
    if (content === published) return
    published = content
    onContentChanged(content)
  }
}

/**
 * A tap on a vertical bar button: [position], and the tapped button's [buttonCenter], in points
 * (dp) from the top left of the app's root view, on a button [buttonSize] points across.
 */
data class VerticalBarTapPoint(
  val position: Offset,
  val buttonCenter: Offset,
  val buttonSize: Float,
)

/** The platform's vertical bar, or null where the platform has none (Android, JVM). */
@Suppress("CompositionLocalAllowlist")
val LocalVerticalBarHost = staticCompositionLocalOf<VerticalBarHost?> { null }

/**
 * Shows [model] in the vertical bar while the caller is composed and the system shows one. Returns
 * whether it did, so the caller can leave out its own copies of those controls. When the bar goes
 * away, this returns false again and the caller shows its own controls.
 */
@Composable
fun showInVerticalBar(model: VerticalBarModel): Boolean {
  val host = LocalVerticalBarHost.current ?: return false
  // Follows the platform's own signal rather than the side status bar's insets, which showing the
  // bar changes for a moment.
  if (!host.isAvailable) return false

  val coveredBySheet = LocalIsCoveredBySheet.current
  // A sheet's or alert's scrim keeps taps from reaching the screen below it, so that screen's
  // controls in the bar don't take them either: Back there would leave the screen with it still up.
  val content = verticalBarContent(if (coveredBySheet) model.disabled() else model)
  val owner = remember { Any() }
  SideEffect { host.show(owner, content, coveredBySheet) }
  DisposableEffect(host, owner) {
    onDispose { host.clear(owner) }
  }
  return true
}

/**
 * Shows a toolbar's icon buttons, such as back, close and help, in the vertical bar, in place of
 * the tabs and menu of the screen it came from. Provided as
 * [build.wallet.ui.components.toolbar.LocalVerticalBarToolbar], which the toolbar calls.
 */
val VerticalBarToolbar: @Composable (IconButtonModel?, IconButtonModel?) -> Boolean =
  { leading, trailing ->
    showInVerticalBar(
      VerticalBarModel(
        leading = leading?.toVerticalBarItem(),
        trailing = trailing?.toVerticalBarItem()
      )
    )
  }

private fun VerticalBarModel.disabled() =
  copy(
    tabs = tabs.map { it.copy(enabled = false) },
    actions = actions.map { it.copy(enabled = false) },
    menu = menu?.let { it.copy(items = it.items.map { item -> item.copy(enabled = false) }) },
    leading = leading?.copy(enabled = false),
    trailing = trailing?.copy(enabled = false)
  )

/**
 * Adds [toolbar]'s icon buttons to the top of the bar, for a screen that shows its own controls
 * there too. Render the toolbar inside [ToolbarButtonsShownInVerticalBar] so it leaves them out.
 */
fun VerticalBarModel.withToolbarButtons(toolbar: ToolbarModel): VerticalBarModel =
  copy(
    leading = toolbar.leadingAccessory?.verticalBarButton()?.toVerticalBarItem(),
    trailing = toolbar.trailingAccessory?.verticalBarButton()?.toVerticalBarItem()
  )

/**
 * Tells the toolbars in [content] that the screen already put their icon buttons in the vertical
 * bar (with [withToolbarButtons]), so they leave them out without publishing their own.
 */
@Composable
fun ToolbarButtonsShownInVerticalBar(content: @Composable () -> Unit) {
  CompositionLocalProvider(
    LocalVerticalBarToolbar provides { leading, trailing -> leading != null || trailing != null },
    content = content
  )
}

private fun IconButtonModel.toVerticalBarItem(): VerticalBarItem? {
  val icon = (iconModel.iconImage as? IconImage.LocalImage)?.icon ?: return null
  return VerticalBarItem(
    id = "toolbar_${icon.name}",
    title = when (icon) {
      Icon.ArrowLeft -> "Back"
      Icon.X -> "Close"
      Icon.Question -> "Help"
      Icon.Refresh -> "Refresh"
      else -> icon.name
    },
    icon = icon,
    enabled = enabled,
    onClick = { onClick() }
  )
}

/** Colors match [build.wallet.ui.components.tabbar.Tab] and the primary button. */
@Composable
private fun verticalBarContent(model: VerticalBarModel): VerticalBarContent {
  val colors = WalletTheme.colors
  val tabs = model.tabs.map { tab ->
    key(tab.id) {
      VerticalBarEntry(
        item = tab,
        image = rememberIconImage(tab.icon),
        tint = if (tab.selected) colors.foreground else colors.foreground30,
        badgeColor = if (tab.badged) colors.warningForeground else null
      )
    }
  }
  val menu = model.menu?.let { menu ->
    val logos = rememberLogoStack(menu.imageUrls.take(MAX_STACKED_LOGOS).toImmutableList())
    VerticalBarMenuEntry(
      menu = menu,
      image = logos?.image ?: rememberIconImage(menu.icon),
      tint = if (menu.prominent) colors.inverseBackground else colors.foreground,
      items = menu.items.map { item ->
        key(item.id) {
          buttonEntry(
            item = item.copy(badged = false),
            iconSize = VerticalBarMenuIconSize,
            logoSize = VerticalBarMenuLogoSize
          )
        }
      },
      originalColors = logos != null,
      iconColor = colors.background,
      labelColor = colors.foreground,
      // Full strength: 60% gray is hard to read on dark glass. Its small caps set it apart.
      headerColor = colors.foreground,
      // Translucent, so it reads on the glass in both themes, where the opaque
      // foreground10 nearly matches dark glass.
      circleColor = colors.foreground.copy(alpha = 0.12f),
      origins = if (logos != null) {
        logos.circles.flatMap { (url, circle) ->
          menu.items.filter { it.imageUrl == url }.map { it.id to circle }
        }.toMap()
      } else {
        menu.splitIcon?.let { (left, right) ->
          mapOf(left to SplitIconLeftHalf, right to SplitIconRightHalf)
        }.orEmpty()
      }
    )
  }
  val (leading, trailing) = listOf(model.leading, model.trailing).map { item ->
    item?.let { key(item.id) { buttonEntry(item) } }
  }
  val actions = model.actions.map { item -> key(item.id) { buttonEntry(item) } }
  return VerticalBarContent(
    tabs = tabs,
    menu = menu,
    leading = leading,
    trailing = trailing,
    actions = actions
  )
}

/** A button or menu item: its icon in the foreground color, dimmed when disabled. */
@Composable
private fun buttonEntry(
  item: VerticalBarItem,
  iconSize: Dp = VerticalBarIconSize,
  logoSize: Dp = VerticalBarLogoSize,
): VerticalBarEntry {
  val colors = WalletTheme.colors
  val logo = rememberLogoStack(listOfNotNull(item.imageUrl).toImmutableList(), logoSize)?.image
  return VerticalBarEntry(
    item = item,
    image = logo ?: rememberIconImage(item.icon, iconSize),
    tint = if (item.enabled) colors.foreground else colors.foreground30,
    badgeColor = if (item.badged) colors.warningForeground else null,
    originalColors = logo != null
  )
}

/**
 * [icon] drawn into an image, for the platform to tint. Redrawn once the icon's artwork loads, and
 * when the theme swaps it.
 */
@Composable
private fun rememberIconImage(
  icon: Icon,
  side: Dp = VerticalBarIconSize,
): ImageBitmap {
  val painter = icon.painter()
  val density = LocalDensity.current
  val layoutDirection = LocalLayoutDirection.current
  return remember(painter, painter.intrinsicSize, density, layoutDirection, side) {
    val sizePx = with(density) { side.toPx() }.roundToInt()
    val image = ImageBitmap(sizePx, sizePx)
    val size = Size(sizePx.toFloat(), sizePx.toFloat())
    CanvasDrawScope().draw(density, layoutDirection, Canvas(image), size) {
      with(painter) { draw(size) }
    }
    image
  }
}

/**
 * Stacked logos drawn into [image], and where each one's circle (by its URL) sits in it, as
 * fractions of its size, front to back.
 */
private class LogoStack(
  val image: ImageBitmap,
  val circles: Map<String, Rect>,
)

/**
 * The images at [urls] drawn as circles, as partner logos are in the app: one fills the icon, or
 * the first is large, at the bottom left, with the others smaller around its upper right, behind
 * it and cut out of by it. Draws the ones that have loaded, or returns null while none have (and
 * if none can).
 */
@Composable
private fun rememberLogoStack(
  urls: ImmutableList<String>,
  side: Dp = VerticalBarLogoSize,
): LogoStack? {
  // Drawn back to front, so the first, in front, comes last.
  val loaded = urls.mapNotNull { url ->
    key(url) { rememberLoadedUrlPainter(url, side)?.let { url to it } }
  }.reversed()
  if (loaded.isEmpty()) return null
  val painters = loaded.map { it.second }
  val density = LocalDensity.current
  val layoutDirection = LocalLayoutDirection.current
  return remember(painters, density, layoutDirection, side) {
    val sizePx = with(density) { side.toPx() }.roundToInt()
    val image = ImageBitmap(sizePx, sizePx)
    val size = Size(sizePx.toFloat(), sizePx.toFloat())
    val gapPx = with(density) { StackedLogoGap.toPx() }
    val circles = logoStackCircles(painters.size, size.width)
    CanvasDrawScope().draw(density, layoutDirection, Canvas(image), size) {
      circles.forEachIndexed { index, circle ->
        if (index > 0) {
          // Clears a ring around this logo, so it reads apart from the one behind it.
          drawOval(
            color = Color.Black,
            topLeft = circle.topLeft - Offset(gapPx, gapPx),
            size = Size(circle.width + gapPx * 2, circle.height + gapPx * 2),
            blendMode = BlendMode.Clear
          )
        }
        clipPath(Path().apply { addOval(circle) }) {
          translate(circle.left, circle.top) {
            with(painters[index]) { draw(circle.size) }
          }
        }
      }
    }
    LogoStack(
      image = image,
      // Drawn back to front, so listed in reverse.
      circles = loaded.zip(circles) { (url, _), circle ->
        url to Rect(
          left = circle.left / size.width,
          top = circle.top / size.height,
          right = circle.right / size.width,
          bottom = circle.bottom / size.height
        )
      }.reversed().toMap()
    )
  }
}

/**
 * Where each of [count] stacked logos sits in an icon [side] across, from back to front. One fills
 * it. Otherwise the last, in front, is large at the bottom left, and the others are smaller around
 * its upper right: one at the diagonal, or two either side of it.
 */
private fun logoStackCircles(
  count: Int,
  side: Float,
): List<Rect> {
  if (count == 1) return listOf(Rect(Offset.Zero, Size(side, side)))
  val main = Rect(Offset(0f, side * 0.28f), Size(side * 0.72f, side * 0.72f))
  val smallRadius = side * 0.21f
  val distance = main.width / 2 + side * 0.05f
  // Degrees up from the right of the large logo's center, for the second logo, then the third.
  val angles = if (count == 2) listOf(45f) else listOf(70f, 20f)
  val smalls = angles.map { degrees ->
    val radians = degrees * PI.toFloat() / 180f
    val center = Offset(
      x = (main.center.x + distance * cos(radians)).coerceIn(smallRadius, side - smallRadius),
      y = (main.center.y - distance * sin(radians)).coerceIn(smallRadius, side - smallRadius)
    )
    Rect(center = center, radius = smallRadius)
  }
  // [rememberLogoStack] reverses its logos to draw them back to front: the third, the second,
  // then the first.
  return smalls.reversed() + main
}

/** Most logos [VerticalBarMenu.imageUrls] stacks. */
private const val MAX_STACKED_LOGOS = 3

/** The ring cleared around each stacked logo, against the one behind it. */
private val StackedLogoGap = 1.5.dp

/** The tab bar's icon size ([build.wallet.ui.model.icon.IconSize.Small]). */
private val VerticalBarIconSize = 24.dp

/** Partner logos are drawn larger than icons, which have padding built into their artwork. */
private val VerticalBarLogoSize = 32.dp

/** Menu items are drawn for the largest the menu shows them, in its tray when unfolded. */
private val VerticalBarMenuIconSize = 28.dp

/** As large as the app's own partner buttons. */
private val VerticalBarMenuLogoSize = 64.dp

/**
 * Where the halves of a [VerticalBarMenu.splitIcon] sit in it, as fractions of its size, for an
 * icon of two side by side glyphs, like [Icon.ArrowsUpDown]'s up and down arrows: each its item's
 * whole icon, centered on that glyph.
 */
private val SplitIconLeftHalf = Rect(center = Offset(0.27f, 0.5f), radius = 0.5f)
private val SplitIconRightHalf = Rect(center = Offset(0.73f, 0.5f), radius = 0.5f)

/** Ids of the Money Home / Security Hub tabs, for [homeVerticalBarTabs]. */
object VerticalBarTabId {
  const val MONEY_HOME = "money_home"
  const val SECURITY_HUB = "security_hub"
}

/**
 * The Money Home and Security Hub tabs, with [selected] (a [VerticalBarTabId]) selected. Icons and
 * titles come from [HomeTab], as in the app's own tab bar.
 */
fun homeVerticalBarTabs(
  selected: String,
  onMoneyHomeClick: () -> Unit,
  onSecurityHubClick: () -> Unit,
  securityHubBadged: Boolean,
): List<VerticalBarItem> {
  val moneyHome = HomeTab.MoneyHome(
    selected = selected == VerticalBarTabId.MONEY_HOME,
    onSelected = onMoneyHomeClick
  )
  val securityHub = HomeTab.SecurityHub(
    selected = selected == VerticalBarTabId.SECURITY_HUB,
    onSelected = onSecurityHubClick,
    badged = securityHubBadged
  )
  return listOf(
    VerticalBarItem(
      id = VerticalBarTabId.MONEY_HOME,
      title = moneyHome.label,
      icon = moneyHome.icon,
      selected = moneyHome.selected,
      onClick = moneyHome.onSelected
    ),
    VerticalBarItem(
      id = VerticalBarTabId.SECURITY_HUB,
      title = securityHub.label,
      icon = securityHub.icon,
      selected = securityHub.selected,
      badged = securityHub.badged,
      onClick = securityHub.onSelected
    )
  )
}

/**
 * Settings for the top of the vertical bar, opened by [accessory], the screen's own settings
 * button (the ⋯), or null if the screen has none.
 */
fun verticalBarSettings(accessory: ToolbarAccessoryModel): VerticalBarItem? {
  val button = (accessory as? ToolbarAccessoryModel.IconAccessory)?.model ?: return null
  return VerticalBarItem(
    id = "settings",
    title = "Settings",
    icon = Icon.EllipsisHorizontal,
    onClick = { button.onClick() }
  )
}
