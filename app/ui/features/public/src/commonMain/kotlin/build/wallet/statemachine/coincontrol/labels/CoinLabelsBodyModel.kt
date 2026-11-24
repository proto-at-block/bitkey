package build.wallet.statemachine.coincontrol.labels

import build.wallet.compose.collections.immutableListOf
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListGroupStyle
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.list.ListItemModel
import build.wallet.ui.model.list.ListItemTitleAlignment
import build.wallet.ui.model.list.ListItemTreatment
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.tokens.LabelType
import dev.zacsweers.redacted.annotations.Redacted
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * The customer's coin labels, laid out like the "Manage labels" sheet in the coin control designs.
 * The Edit / Done pill switches between the plain list and edit mode. In edit mode, tapping a label
 * opens it to rename or delete it, and the footer button adds a label. Outside edit mode, rows have
 * no tap action yet, and the footer button closes the screen. Entering and leaving edit mode
 * crossfades both buttons and slides the rows' chevrons in or out.
 *
 * @property labels the customer's labels in creation order. Empty shows "No labels yet".
 * @property isEditing whether edit mode is on. The toggle is hidden while there are no labels.
 */
data class CoinLabelsBodyModel(
  override val onBack: () -> Unit,
  val labels: ImmutableList<CoinLabelRowModel>,
  val isEditing: Boolean,
  val onToggleEditing: () -> Unit,
  val onAddLabel: () -> Unit,
) : FormBodyModel(
    id = CoinLabelsEventTrackerScreenId.COIN_LABELS,
    onBack = onBack,
    toolbar = ToolbarModel(
      leadingAccessory = BackAccessory(onClick = onBack),
      trailingAccessory = when {
        labels.isEmpty() -> null
        else -> ToolbarAccessoryModel.ButtonAccessory(
          model = ButtonModel(
            text = if (isEditing) "Done" else "Edit",
            leadingIcon = Icon.Check.takeIf { isEditing },
            treatment = ButtonModel.Treatment.Secondary,
            size = ButtonModel.Size.Compact,
            onClick = StandardClick(onToggleEditing),
            animateContentChanges = true
          )
        )
      }
    ),
    header = FormHeaderModel(headline = "Manage labels", subline = null),
    mainContentList = immutableListOf(
      FormMainContentModel.ListGroup(
        listGroupModel = ListGroupModel(
          header = when (labels.size) {
            1 -> "1 label"
            else -> "${labels.size} labels"
          },
          items = when {
            labels.isEmpty() -> listOf(
              ListItemModel(
                title = "No labels yet",
                titleAlignment = ListItemTitleAlignment.CENTER,
                secondaryText = "Add your first label to get started.",
                treatment = ListItemTreatment.SECONDARY
              )
            )
            else -> labels.map { it.toListItemModel(isEditing) }
          }.toImmutableList(),
          style = ListGroupStyle.DIVIDER
        )
      )
    ),
    primaryButton = when {
      isEditing || labels.isEmpty() -> ButtonModel(
        text = "Add new label",
        size = ButtonModel.Size.Footer,
        onClick = StandardClick(onAddLabel),
        animateContentChanges = true
      )
      else -> ButtonModel(
        text = "Done",
        size = ButtonModel.Size.Footer,
        onClick = StandardClick(onBack),
        animateContentChanges = true
      )
    }
  )

/**
 * @property onEdit opens the label to rename or delete it. Only reachable in edit mode.
 */
data class CoinLabelRowModel(
  val id: String,
  @Redacted val name: String,
  val onEdit: () -> Unit,
)

private fun CoinLabelRowModel.toListItemModel(isEditing: Boolean) =
  ListItemModel(
    title = name,
    titleType = LabelType.Body2MonoCaps,
    trailingAccessory = ListItemAccessory.drillIcon().takeIf { isEditing },
    onClick = onEdit.takeIf { isEditing },
    animateTrailingAccessory = true
  )
