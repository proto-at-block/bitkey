package build.wallet

import platform.UIKit.UIColor
import platform.UIKit.UIImage
import platform.UIKit.UIViewController

/**
 * Used to render the iOS app entirely with Compose Multiplatform UI.
 */
interface ComposeIosAppUIController {
  val viewController: UIViewController

  /**
   * Called with the controls to show in the system's vertical bar (the side status bar strip on
   * the iPhone Duo, folded or unfolded), or null when the current screen has none.
   */
  var onVerticalBarChanged: ((VerticalBarSpec?) -> Unit)?

  /**
   * Whether the system shows a vertical bar beside the app. Set by the host as it appears and
   * goes away; screens only publish controls to [onVerticalBarChanged] while it's true.
   */
  var isVerticalBarAvailable: Boolean

  /**
   * Returns where the user just tapped one of the vertical bar's top buttons, in points in
   * [viewController]'s view, or the middle of its leading (else trailing) button when the last
   * touch wasn't on one. Null when the bar has no top buttons. Set by the host, so a screen can
   * animate out of or into the button, as Send's QR scanner does.
   */
  var verticalBarTap: (() -> VerticalBarTap?)?

  /**
   * Called with how dark to dim the vertical bar, from 0 (not at all) to 1 (black), so it fades
   * with a scrim over the app. Set by the host.
   */
  var onVerticalBarScrimChanged: ((Double) -> Unit)?
}

/**
 * A tap at ([x], [y]) on a bar button centered at ([buttonX], [buttonY]) and [buttonSize] across, in
 * points, as UIKit lays views out.
 */
data class VerticalBarTap(
  val x: Double,
  val y: Double,
  val buttonX: Double,
  val buttonY: Double,
  val buttonSize: Double,
)

/**
 * The controls in the system's vertical bar: [tabs] anchored at the bottom, the screen's
 * [actions] above them, [menu], a button above those that opens a menu of its actions, and
 * [leading] and [trailing] at the top, as in a toolbar.
 */
data class VerticalBarSpec(
  val tabs: List<VerticalBarItemSpec>,
  val menu: VerticalBarMenuSpec?,
  val leading: VerticalBarItemSpec?,
  val trailing: VerticalBarItemSpec?,
  val actions: List<VerticalBarItemSpec>,
)

/**
 * A control in the system's vertical bar. [image] is a template image, drawn in [tint], unless it
 * keeps its own colors, as a partner's logo does. [key] is stable across updates.
 */
data class VerticalBarItemSpec(
  val key: String,
  val title: String,
  val image: UIImage,
  val tint: UIColor,
  val selected: Boolean,
  val enabled: Boolean,
  /** The badge dot's color, or null for no badge. */
  val badgeColor: UIColor?,
  val onClick: () -> Unit,
)

/**
 * A button that opens a menu of [items]. A [prominent] one is filled with [tint], its icon drawn in
 * [iconColor]; otherwise its icon is drawn in [tint], like the bar's other buttons.
 *
 * The menu is titled [title], in [headerColor], with each item's label in [labelColor] and its
 * icon on a circle of [circleColor]. As it opens, the items in [origins] (by key) start from their
 * spots in [image], and the others appear.
 */
data class VerticalBarMenuSpec(
  val key: String,
  val title: String,
  val image: UIImage,
  val tint: UIColor,
  val items: List<VerticalBarItemSpec>,
  val prominent: Boolean,
  val iconColor: UIColor,
  val labelColor: UIColor,
  val headerColor: UIColor,
  val circleColor: UIColor,
  val origins: Map<String, VerticalBarMenuOrigin>,
)

/**
 * Where in a menu button's image an item starts as the menu opens, as fractions of the image's
 * size. [order] counts from 0, in front: stacked partner logos overlap, each cut around those in
 * front of it.
 */
data class VerticalBarMenuOrigin(
  val x: Double,
  val y: Double,
  val width: Double,
  val height: Double,
  val order: Int,
)
