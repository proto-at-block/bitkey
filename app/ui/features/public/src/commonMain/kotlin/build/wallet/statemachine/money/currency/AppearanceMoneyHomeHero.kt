package build.wallet.statemachine.money.currency

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.core.Icon
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.layout.CollapsedMoneyView
import build.wallet.ui.components.layout.CollapsibleLabelContainer
import build.wallet.ui.model.ComposeModel
import build.wallet.ui.theme.LocalTheme
import build.wallet.ui.theme.Theme
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import build.wallet.ui.tokens.painter

/** A money movement action on the Home screen, with the icon Home shows for it. */
enum class MoneyHomeHeroAction(val icon: Icon) {
  Buy(Icon.Plus),
  Sell(Icon.Minus),
  Send(Icon.ArrowUp),
  Receive(Icon.ArrowDown),
}

/**
 * Actions shown on the Home screen of an account with money movement: Send and Receive always,
 * with Buy and Sell when the customer hasn't hidden them. Matches Home's left-to-right order.
 */
fun moneyHomeHeroActions(
  isBuyVisible: Boolean,
  isSellVisible: Boolean,
): List<MoneyHomeHeroAction> =
  buildList {
    if (isBuyVisible) add(MoneyHomeHeroAction.Buy)
    if (isSellVisible) add(MoneyHomeHeroAction.Sell)
    add(MoneyHomeHeroAction.Send)
    add(MoneyHomeHeroAction.Receive)
  }

/**
 * @property actions Money movement actions the customer's Home screen shows, in Home's order.
 * Empty when Home has no money movement actions (Lite accounts).
 */
data class MoneyHomeHeroModel(
  val primaryAmount: String,
  val secondaryAmount: String,
  val isHidden: Boolean,
  val isPriceGraphEnabled: Boolean,
  val selectedSection: AppearanceSection,
  /** Draws Home on an iPhone Duo instead of a standard iPhone. Null on other devices. */
  val iPhoneDuo: IPhoneDuoMockupModel? = null,
  val actions: List<MoneyHomeHeroAction> = MoneyHomeHeroAction.entries,
) : ComposeModel {
  @Composable
  override fun render(modifier: Modifier) {
    if (iPhoneDuo != null) {
      IPhoneDuoMoneyHomeHero(hero = this, duo = iPhoneDuo, modifier = modifier)
    } else {
      IPhoneMoneyHomeHero(modifier)
    }
  }

  @Composable
  private fun IPhoneMoneyHomeHero(modifier: Modifier = Modifier) {
    val isDarkMode = LocalTheme.current == Theme.DARK
    // Resolve every action's painter and presence unconditionally so composition stays stable as
    // actions toggle. Each action's presence grows from 0 to 1 as it's shown and shrinks back as
    // it's hidden; it's read only while drawing, so toggling redraws the row without recomposing.
    val actionPainters = MoneyHomeHeroAction.entries.associateWith { it.icon.painter() }
    val actionPresences = MoneyHomeHeroAction.entries.associateWith { action ->
      animateFloatAsState(
        targetValue = if (action in actions) 1f else 0f,
        animationSpec = tween(durationMillis = 300, easing = HeroEasing),
        label = "actionPresence"
      )
    }

    val scale by animateFloatAsState(
      targetValue = selectedSection.heroScale,
      animationSpec = tween(durationMillis = 300, easing = HeroEasing),
      label = "scale"
    )

    val scaleBalance by animateFloatAsState(
      targetValue = selectedSection.heroBalanceScale,
      animationSpec = tween(durationMillis = 300, easing = HeroEasing),
      label = "scaleBalance"
    )

    val balanceOffsetY by animateDpAsState(
      targetValue = when (selectedSection) {
        AppearanceSection.DISPLAY -> (-38).dp
        AppearanceSection.CURRENCY -> 4.dp
        AppearanceSection.PRIVACY -> 35.dp
      },
      animationSpec = tween(durationMillis = 300, easing = HeroEasing),
      label = "balanceOffsetY"
    )

    val offsetY by animateDpAsState(
      targetValue = when (selectedSection) {
        AppearanceSection.DISPLAY -> 0.dp
        AppearanceSection.CURRENCY -> 60.dp
        AppearanceSection.PRIVACY -> 140.dp
      },
      animationSpec = tween(durationMillis = 300, easing = HeroEasing),
      label = "offsetY"
    )

    Box(modifier = modifier) {
      // Fades between the art with and without the price graph as it's shown and hidden.
      Crossfade(
        targetState = isPriceGraphEnabled,
        animationSpec = tween(durationMillis = 300, easing = HeroEasing),
        label = "priceGraph",
        modifier = Modifier
          .align(Alignment.Center)
          .clipToBounds()
          .background(
            color = WalletTheme.colors.subtleBackground,
            shape = RoundedCornerShape(12.dp)
          )
          .offset { IntOffset(0, offsetY.roundToPx()) }
          .fillMaxWidth()
          .height(200.dp)
          .graphicsLayer {
            scaleX = scale
            scaleY = scale
          }
      ) { showsPriceGraph ->
        val artwork = when {
          isDarkMode && showsPriceGraph -> Icon.MoneyHomeHeroDarkWithGraph
          isDarkMode -> Icon.MoneyHomeHeroDarkNoGraph
          showsPriceGraph -> Icon.MoneyHomeHeroLightWithGraph
          else -> Icon.MoneyHomeHeroLightNoGraph
        }.painter()
        Image(
          painter = artwork,
          contentDescription = "money home hero",
          alignment = Alignment.TopCenter,
          modifier = Modifier
            .fillMaxSize()
            .drawWithContent {
              drawContent()
              drawActionButtons(
                artwork = artwork,
                actions = MoneyHomeHeroAction.entries.map { action ->
                  ActionButton(
                    icon = actionPainters.getValue(action),
                    presence = actionPresences.getValue(action).value
                  )
                },
                isDarkMode = isDarkMode
              )
            }
        )
      }

      HeroBalance(
        modifier = Modifier
          .padding(vertical = 64.dp)
          .align(Alignment.TopCenter)
          .offset { IntOffset(0, balanceOffsetY.roundToPx()) }
          .graphicsLayer {
            scaleX = scaleBalance
            scaleY = scaleBalance
          }
      )
    }
  }

  /** The balance as Home shows it, collapsing when [isHidden]. */
  @Composable
  internal fun HeroBalance(modifier: Modifier = Modifier) {
    CollapsibleLabelContainer(
      modifier = modifier,
      collapsed = isHidden,
      verticalArrangement = Arrangement.Center,
      horizontalAlignment = Alignment.CenterHorizontally,
      topContent = { Label(primaryAmount, type = LabelType.Body2Bold) },
      bottomContent = {
        Label(
          secondaryAmount,
          type = LabelType.Body4Medium,
          treatment = LabelTreatment.Secondary
        )
      },
      collapsedContent = { placeholder ->
        CollapsedMoneyView(
          height = 16.dp,
          shimmer = !placeholder
        )
      }
    )
  }
}

/**
 * The iPhone Duo the Appearance hero draws Home on, [isUnfolded] or folded. [onToggleFold]
 * switches between them, so you can preview Home on the other display.
 */
data class IPhoneDuoMockupModel(
  val isUnfolded: Boolean,
  val onToggleFold: () -> Unit,
)

internal val HeroEasing = CubicBezierEasing(0.645f, 0.045f, 0.355f, 1f)

/** How far the hero zooms in on the phone for each section. */
internal val AppearanceSection.heroScale: Float
  get() = when (this) {
    AppearanceSection.DISPLAY -> .9f
    AppearanceSection.CURRENCY -> 1.2f
    AppearanceSection.PRIVACY -> 2.0f
  }

/** How large the balance draws for each section, so it stays legible as the hero zooms. */
internal val AppearanceSection.heroBalanceScale: Float
  get() = when (this) {
    AppearanceSection.DISPLAY -> .4f
    AppearanceSection.CURRENCY -> .6f
    AppearanceSection.PRIVACY -> 1.1f
  }

// The hero artwork leaves the action row blank so it can be drawn to match the customer's Home.
// Geometry is in the artwork's pixel space and matches the placeholders the artwork used to
// include, so the row lines up with the rest of the illustrated screen.
private const val ACTION_ROW_LEFT_PX = 60f
private const val ACTION_ROW_WIDTH_PX = 539f
private const val ACTION_CIRCLE_CENTER_Y_PX = 465.5f
private const val ACTION_CIRCLE_RADIUS_PX = 52f

// Home draws 24dp icons in 80dp circles; keep the same proportion.
private const val ACTION_ICON_SIZE_PX = ACTION_CIRCLE_RADIUS_PX * 2f * 24f / 80f
private const val ACTION_LABEL_TOP_PX = 528f
private const val ACTION_LABEL_WIDTH_PX = 72f
private const val ACTION_LABEL_HEIGHT_PX = 24f

// Placeholder fills sampled from the hero artwork.
private val LIGHT_ACTION_CIRCLE_COLOR = Color(0xFFF6F6F6)
private val LIGHT_ACTION_LABEL_COLOR = Color(0xFFE5E5E5)
private val DARK_ACTION_CIRCLE_COLOR = Color(0xFF1A1A1A)
private val DARK_ACTION_LABEL_COLOR = Color(0xFF1A1A1A)

// Muted so the glyphs read as part of the skeleton illustration rather than live controls.
private val LIGHT_ACTION_ICON_COLOR = Color(0xFFB3B3B3)
private val DARK_ACTION_ICON_COLOR = Color(0xFF5C5C5C)

/** An action button to draw, with its [presence] from 0 (hidden) to 1 (shown). */
private class ActionButton(
  val icon: Painter,
  val presence: Float,
)

/**
 * Draws [actions] into the hero [artwork], laid out like the Home screen's money movement row:
 * each button gets an equal slot of the full four-button row, with a placeholder caption beneath,
 * and the visible buttons are centered, so hiding some keeps the rest close together. A button's
 * slot and size scale with its presence, so as one is shown or hidden it grows in or shrinks out
 * while the others slide over. [actions] holds every action, hidden ones with zero presence.
 * Assumes the artwork is drawn with ContentScale.Fit and Alignment.TopCenter.
 */
private fun DrawScope.drawActionButtons(
  artwork: Painter,
  actions: List<ActionButton>,
  isDarkMode: Boolean,
) {
  val intrinsicSize = artwork.intrinsicSize
  val totalPresence = actions.sumOf { it.presence.toDouble() }.toFloat()
  if (totalPresence <= 0f || intrinsicSize.width <= 0f || intrinsicSize.height <= 0f) return

  val pxScale = minOf(size.width / intrinsicSize.width, size.height / intrinsicSize.height)
  val artworkLeft = (size.width - intrinsicSize.width * pxScale) / 2f
  fun x(px: Float) = artworkLeft + px * pxScale
  fun y(px: Float) = px * pxScale

  val circleColor = if (isDarkMode) DARK_ACTION_CIRCLE_COLOR else LIGHT_ACTION_CIRCLE_COLOR
  val labelColor = if (isDarkMode) DARK_ACTION_LABEL_COLOR else LIGHT_ACTION_LABEL_COLOR
  val iconColorFilter = ColorFilter.tint(
    if (isDarkMode) DARK_ACTION_ICON_COLOR else LIGHT_ACTION_ICON_COLOR
  )

  val fullSlotWidthPx = ACTION_ROW_WIDTH_PX / actions.size
  var slotLeftPx = ACTION_ROW_LEFT_PX + (ACTION_ROW_WIDTH_PX - fullSlotWidthPx * totalPresence) / 2f
  for (action in actions) {
    val presence = action.presence
    if (presence <= 0f) continue
    val slotWidthPx = fullSlotWidthPx * presence
    val centerXPx = slotLeftPx + slotWidthPx / 2f
    slotLeftPx += slotWidthPx

    val circleCenter = Offset(x(centerXPx), y(ACTION_CIRCLE_CENTER_Y_PX))
    drawCircle(
      color = circleColor,
      radius = ACTION_CIRCLE_RADIUS_PX * pxScale * presence,
      center = circleCenter,
      alpha = presence
    )
    val iconSize = ACTION_ICON_SIZE_PX * pxScale * presence
    translate(left = circleCenter.x - iconSize / 2f, top = circleCenter.y - iconSize / 2f) {
      with(action.icon) {
        draw(size = Size(iconSize, iconSize), alpha = presence, colorFilter = iconColorFilter)
      }
    }
    val labelWidthPx = ACTION_LABEL_WIDTH_PX * presence
    val labelSize = Size(labelWidthPx * pxScale, ACTION_LABEL_HEIGHT_PX * pxScale * presence)
    drawRoundRect(
      color = labelColor,
      topLeft = Offset(x(centerXPx - labelWidthPx / 2f), y(ACTION_LABEL_TOP_PX)),
      size = labelSize,
      cornerRadius = CornerRadius(labelSize.height / 2f),
      alpha = presence
    )
  }
}
