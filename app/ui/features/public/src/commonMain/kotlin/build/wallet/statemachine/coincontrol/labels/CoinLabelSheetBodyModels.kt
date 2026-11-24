package build.wallet.statemachine.coincontrol.labels

import androidx.compose.ui.text.AnnotatedString
import build.wallet.bitcoin.metadata.UtxoLabel
import build.wallet.compose.collections.immutableListOfNotNull
import build.wallet.statemachine.core.LabelModel.StringWithStyledSubstringModel
import build.wallet.statemachine.core.LabelModel.StringWithStyledSubstringModel.StyledSubstring
import build.wallet.statemachine.core.LabelModel.StringWithStyledSubstringModel.SubstringStyle
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.form.RenderContext
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.input.TextFieldModel
import build.wallet.ui.model.input.TextFieldModel.Capitalization
import dev.zacsweers.redacted.annotations.Redacted

/**
 * Sheet for naming a new label, or for renaming or deleting an existing one.
 *
 * @property isNewLabel whether this names a new label. An existing label can also be deleted.
 * @property canSave whether the name can be saved: not blank and not already used by another
 * label. Saving an existing label's unchanged name just closes the sheet.
 * @property errorText why the name can't be saved, or why saving or deleting failed.
 */
data class CoinLabelNameBodyModel(
  @Redacted val name: String,
  val isNewLabel: Boolean,
  val canSave: Boolean,
  val isSaving: Boolean,
  val errorText: String?,
  val onNameChange: (String) -> Unit,
  val onSave: () -> Unit,
  val onDelete: () -> Unit,
  val onClose: () -> Unit,
) : FormBodyModel(
    id = when {
      isNewLabel -> CoinLabelsEventTrackerScreenId.COIN_LABEL_ADD
      else -> CoinLabelsEventTrackerScreenId.COIN_LABEL_EDIT
    },
    onBack = onClose,
    toolbar = null,
    header = when {
      isNewLabel -> FormHeaderModel(
        headline = "Add new label",
        subline = "Add a new category for labeling your UTXOs."
      )
      else -> FormHeaderModel(
        headline = "Edit label",
        subline = "Manage this label used for your UTXOs."
      )
    },
    mainContentList = immutableListOfNotNull(
      FormMainContentModel.TextInput(
        fieldModel = TextFieldModel(
          value = name,
          placeholderText = "Label name",
          onValueChange = { newValue, _ -> onNameChange(newValue) },
          keyboardType = TextFieldModel.KeyboardType.Default,
          enableAutoCorrect = true,
          capitalization = Capitalization.Sentences,
          onDone = onSave.takeIf { canSave && !isSaving },
          maxLength = UtxoLabel.MAX_NAME_LENGTH,
          testTag = "coin-label-name-input"
        )
      ),
      errorText?.let {
        FormMainContentModel.AnnotatedText(
          text = AnnotatedString(it),
          treatment = LabelTreatment.Destructive
        )
      }
    ),
    primaryButton = ButtonModel(
      text = if (isNewLabel) "Save" else "Done",
      size = ButtonModel.Size.Footer,
      isLoading = isSaving,
      isEnabled = canSave && !isSaving,
      onClick = StandardClick(onSave)
    ),
    secondaryButton = when {
      isNewLabel -> null
      else -> ButtonModel(
        text = "Delete label",
        size = ButtonModel.Size.Footer,
        treatment = ButtonModel.Treatment.SecondaryDestructive,
        isEnabled = !isSaving,
        onClick = StandardClick(onDelete)
      )
    },
    renderContext = RenderContext.Sheet
  )

/**
 * Sheet asking the customer to confirm deleting a label.
 *
 * @property errorText why deleting failed, or `null`.
 */
data class ConfirmDeleteCoinLabelBodyModel(
  @Redacted val labelName: String,
  val isDeleting: Boolean,
  val errorText: String?,
  val onDelete: () -> Unit,
  val onCancel: () -> Unit,
) : FormBodyModel(
    id = CoinLabelsEventTrackerScreenId.COIN_LABEL_DELETE_CONFIRMATION,
    onBack = onCancel,
    toolbar = null,
    header = FormHeaderModel(
      headline = "Delete label",
      sublineModel = deleteSubline(labelName)
    ),
    mainContentList = immutableListOfNotNull(
      errorText?.let {
        FormMainContentModel.AnnotatedText(
          text = AnnotatedString(it),
          treatment = LabelTreatment.Destructive
        )
      }
    ),
    primaryButton = ButtonModel(
      text = "Delete",
      size = ButtonModel.Size.Footer,
      treatment = ButtonModel.Treatment.PrimaryDestructive,
      isLoading = isDeleting,
      isEnabled = !isDeleting,
      onClick = StandardClick(onDelete)
    ),
    secondaryButton = ButtonModel(
      text = "Cancel",
      size = ButtonModel.Size.Footer,
      treatment = ButtonModel.Treatment.Secondary,
      isEnabled = !isDeleting,
      onClick = StandardClick(onCancel)
    ),
    renderContext = RenderContext.Sheet
  )

/** "Are you sure you want to delete the **[labelName]** label? …", with the name in bold. */
private fun deleteSubline(labelName: String): StringWithStyledSubstringModel {
  val prefix = "Are you sure you want to delete the "
  return StringWithStyledSubstringModel(
    string = "$prefix$labelName label? It will be removed from all UTXOs.",
    styledSubstrings = listOf(
      StyledSubstring(
        range = prefix.length..<prefix.length + labelName.length,
        style = SubstringStyle.BoldStyle
      )
    )
  )
}
