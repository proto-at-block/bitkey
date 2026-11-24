package build.wallet.statemachine.coincontrol

import build.wallet.statemachine.core.Icon
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.icon.IconTint
import build.wallet.ui.model.list.CoachmarkLabelModel
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.list.ListItemModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * One coin (UTXO) in a coin control list: what it is, its amount, and whether it's locked.
 *
 * Shared by every screen that lists coins, so it carries no screen-specific behavior. The screen
 * decides whether rows can be selected and what tapping one does.
 *
 * @property id stable key for the coin, unique within a list.
 * @property titleText the shortened address the coin was received at, such as "bc1q...7m2x".
 * @property detailText when the coin confirmed, such as "Oct 28 at 10:11 am", "Confirmed" when that time isn't known, or "Pending".
 * @property amountText the coin's amount in the customer's fiat currency, or in bitcoin when
 * there's no exchange rate.
 * @property secondaryAmountText the coin's amount in bitcoin, under [amountText], or `null` when
 * [amountText] is already in bitcoin.
 * @property labelNames the coin's label names, in the order the customer created them.
 * @property isFrozen whether the coin is frozen, which customers see as "locked".
 * @property selection whether and how the row can be selected, or `null` for a list without
 * selection.
 * @property onClick called when the row is tapped. Ignored when [selection] is set, since tapping
 * a selectable row toggles it.
 * @property onShowDetails opens the coin's details, or `null` when the list doesn't link to them.
 * Only used on rows with [selection]; a list without selection opens details with [onClick].
 * With it set, tapping the row opens the details and the checkbox selects the coin.
 */
data class CoinRowModel(
  val id: String,
  val titleText: String,
  val detailText: String,
  val amountText: String,
  val secondaryAmountText: String? = null,
  val labelNames: ImmutableList<String> = persistentListOf(),
  val isFrozen: Boolean,
  val selection: CoinRowSelectionModel? = null,
  val onClick: (() -> Unit)? = null,
  val onShowDetails: (() -> Unit)? = null,
)

/**
 * @property isEnabled whether the customer can change this row's selection.
 */
data class CoinRowSelectionModel(
  val isSelected: Boolean,
  val isEnabled: Boolean,
  val onToggle: () -> Unit,
)

/**
 * Follows the coin control Figma's coin cell with design system list item parts.
 *
 * - Leading: a check circle when the row can be selected, or a lock in its place for a locked
 *   coin. List items have one leading slot, so the bitcoin avatar only shows on rows without
 *   selection.
 * - Title: the shortened address, with a "LOCKED" tag after it for a locked coin. The tag is the
 *   list item's coachmark label, which has no icon.
 * - Under the title: the date, then the label names in capitals on their own line. List items
 *   have no chips, so the labels are text.
 * - Right side: the fiat amount, with the bitcoin amount under it.
 *
 * The check circle is a plain icon rather than a checkbox accessory, which has its own tap
 * handler, so one tap can't toggle the coin twice. A selectable row sets [ListItemModel.checked],
 * so TalkBack and VoiceOver announce it as a checked or unchecked checkbox.
 *
 * With [CoinRowModel.onShowDetails] set, the row follows Figma's "Drill down to coin detail view":
 * tapping the row opens the coin's details, and the leading checkbox, which handles its own taps
 * and is announced as a checkbox, toggles the selection. A locked coin keeps its lock and opens its
 * details too, which is how it's unlocked.
 */
fun CoinRowModel.toListItemModel(): ListItemModel {
  val selection = selection
  return ListItemModel(
    title = titleText,
    coachmarkLabel = LockedTag.takeIf { isFrozen },
    secondaryText = buildList {
      add(detailText)
      if (labelNames.isNotEmpty()) add(labelNames.joinToString(" · ") { it.uppercase() })
    }.joinToString("\n"),
    sideText = amountText,
    secondarySideText = secondaryAmountText,
    leadingAccessory = when {
      selection == null -> ListItemAccessory.CircularIconAccessory(
        icon = Icon.Bitcoin,
        circleSize = IconSize.Large,
        iconSize = IconSize.Accessory
      )
      isFrozen -> ListItemAccessory.IconAccessory(
        model = IconModel(
          icon = Icon.Lock,
          iconSize = IconSize.Regular,
          iconTint = IconTint.On30
        )
      )
      onShowDetails != null -> ListItemAccessory.CheckboxAccessory(
        isChecked = selection.isSelected,
        onClick = selection.onToggle,
        isEnabled = selection.isEnabled,
        testTag = "coin-checkbox",
        // The row's tap opens details, so screen readers select the coin with the checkbox.
        accessibilityLabel = "Select $titleText"
      )
      else -> ListItemAccessory.IconAccessory(
        model = IconModel(
          icon = if (selection.isSelected) Icon.SmallIconCheckFilled else Icon.CircleStroked,
          iconSize = IconSize.Regular,
          iconTint = if (selection.isSelected) IconTint.Foreground else IconTint.On30
        )
      )
    },
    enabled = selection?.isEnabled ?: true,
    selected = selection?.isSelected ?: false,
    // With details, the checkbox is the toggle, so the row isn't announced as one too.
    checked = selection?.isSelected?.takeIf { onShowDetails == null },
    onClick = when {
      selection == null -> onClick
      onShowDetails != null -> onShowDetails
      else -> selection.onToggle.takeIf { selection.isEnabled }
    }
  )
}

private val LockedTag = CoachmarkLabelModel(text = "LOCKED")
