package build.wallet.ui.model.list

import build.wallet.statemachine.core.LabelModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.coachmark.CoachmarkModel
import build.wallet.ui.model.icon.IconAlignmentInBackground
import build.wallet.ui.model.icon.IconButtonModel
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconTint.On10
import build.wallet.ui.model.list.ListItemAccessory.*
import build.wallet.ui.model.list.ListItemAccessoryAlignment.CENTER
import build.wallet.ui.model.switch.SwitchModel
import build.wallet.ui.tokens.LabelType

data class ListItemModel(
  val title: String,
  val titleAlignment: ListItemTitleAlignment = ListItemTitleAlignment.LEFT,
  val listItemTitleBackgroundTreatment: ListItemTitleBackgroundTreatment? = null,
  val secondaryText: String? = null,
  val secondaryTextTint: ListItemSideTextTint = ListItemSideTextTint.SECONDARY,
  val sideText: String? = null,
  val secondarySideText: String? = null,
  val leadingAccessoryAlignment: ListItemAccessoryAlignment = CENTER,
  val leadingAccessory: ListItemAccessory? = null,
  val trailingAccessory: ListItemAccessory? = null,
  val specialTrailingAccessory: ListItemAccessory? = null,
  val topAccessory: ListItemAccessory? = null,
  var treatment: ListItemTreatment = ListItemTreatment.PRIMARY,
  val sideTextTint: ListItemSideTextTint = ListItemSideTextTint.PRIMARY,
  val titleType: LabelType? = null,
  val secondarySideTextType: LabelType = LabelType.Body3Regular,
  val enabled: Boolean = true,
  val selected: Boolean = false,
  val coachmarkLabel: CoachmarkLabelModel? = null,
  val onClick: (() -> Unit)? = null,
  val pickerMenu: ListItemPickerMenu<*>? = null,
  val titleLabel: LabelModel? = null,
  val coachmark: CoachmarkModel? = null,
  val allowFontScaling: Boolean = true,
  val isLoading: Boolean = false,
  val explainer: ListItemExplainer? = null,
  val titleSingleLine: Boolean = false,
  /**
   * Set for a row that the customer checks or unchecks by tapping it, so assistive technology
   * announces it as a checkbox in this state. `null` for other rows.
   */
  val checked: Boolean? = null,
  /**
   * When `true`, [trailingAccessory] fades and slides in or out when it's added or removed. Off by
   * default, so the accessory appears and disappears at once.
   */
  val animateTrailingAccessory: Boolean = false,
)

/**
 * Model for an explainer box that displays explanatory text below a list item.
 */
data class ListItemExplainer(
  val title: String? = null,
  val subtitle: String? = null,
  val iconButton: IconButtonModel? = null,
  val showTopDivider: Boolean = false,
)

enum class ListItemTitleAlignment {
  LEFT,
  CENTER,
}

enum class ListItemAccessoryAlignment {
  TOP,
  CENTER,
}

enum class ListItemTreatment {
  PRIMARY,
  SECONDARY,
  TERTIARY,
  PRIMARY_TITLE,
  SECONDARY_DISPLAY,
  QUATERNARY,
  INFO,
  DESTRUCTIVE,
}

enum class ListItemTitleBackgroundTreatment {
  RECOVERY,
}

enum class ListItemSideTextTint {
  PRIMARY,
  SECONDARY,
  GREEN,
}

fun ListItemAccessory.disable(): ListItemAccessory {
  return when (this) {
    is ButtonAccessory ->
      ButtonAccessory(
        model =
          ButtonModel(
            text = model.text,
            isEnabled = false,
            isLoading = model.isLoading,
            leadingIcon = model.leadingIcon,
            treatment = model.treatment,
            size = model.size,
            onClick = StandardClick {}
          )
      )
    is IconAccessory ->
      IconAccessory(
        iconPadding = iconPadding,
        opticalOffsetX = opticalOffsetX,
        model =
          IconModel(
            iconImage = model.iconImage,
            iconSize = model.iconSize,
            iconBackgroundType = model.iconBackgroundType,
            iconTint = On10,
            text = model.text,
            iconAlignmentInBackground = IconAlignmentInBackground.Center
          ),
        testTag = testTag
      )
    is SwitchAccessory ->
      SwitchAccessory(
        model =
          SwitchModel(
            checked = model.checked,
            onCheckedChange = model.onCheckedChange,
            enabled = false,
            testTag = model.testTag
          )
      )
    is TextAccessory -> this
    is CircularCharacterAccessory -> this
    is CircularIconAccessory -> this
    is ContactAvatarAccessory -> this
    is CheckboxAccessory -> copy(onClick = {}, isEnabled = false)
  }
}
