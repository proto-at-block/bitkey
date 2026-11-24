package build.wallet.ui.app.coincontrol

import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.statemachine.coincontrol.labels.CoinLabelNameBodyModel
import build.wallet.statemachine.coincontrol.labels.CoinLabelRowModel
import build.wallet.statemachine.coincontrol.labels.CoinLabelsBodyModel
import build.wallet.statemachine.coincontrol.labels.ConfirmDeleteCoinLabelBodyModel
import build.wallet.ui.app.core.form.FormScreen
import build.wallet.ui.app.paparazzi.snapshotSheet
import io.kotest.core.spec.style.FunSpec
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

class CoinLabelsScreenSnapshots : FunSpec({
  val paparazzi = paparazziExtension()

  test("coin labels screen - list") {
    paparazzi.snapshot {
      FormScreen(coinLabelsModel(isEditing = false))
    }
  }

  test("coin labels screen - empty") {
    paparazzi.snapshot {
      FormScreen(coinLabelsModel(isEditing = false, names = emptyList()))
    }
  }

  test("coin labels screen - editing") {
    paparazzi.snapshot {
      FormScreen(coinLabelsModel(isEditing = true))
    }
  }

  test("coin labels screen - add label") {
    paparazzi.snapshotSheet(
      nameModel(name = "", isNewLabel = true, canSave = false)
    )
  }

  test("coin labels screen - edit label") {
    paparazzi.snapshotSheet(
      nameModel(name = "Long-term savings", isNewLabel = false, canSave = true)
    )
  }

  test("coin labels screen - name already used") {
    paparazzi.snapshotSheet(
      nameModel(
        name = "exchange",
        isNewLabel = true,
        canSave = false,
        errorText = "You already have a label with this name."
      )
    )
  }

  test("coin labels screen - delete confirmation") {
    paparazzi.snapshotSheet(
      ConfirmDeleteCoinLabelBodyModel(
        labelName = "Savings",
        isDeleting = false,
        errorText = null,
        onDelete = {},
        onCancel = {}
      )
    )
  }
})

private val labelNames = persistentListOf("Savings", "Exchange", "Gift from family", "Non-KYC")

private fun coinLabelsModel(
  isEditing: Boolean,
  names: List<String> = labelNames,
) = CoinLabelsBodyModel(
  onBack = {},
  labels = names.mapIndexed { index, name ->
    CoinLabelRowModel(id = "label-$index", name = name, onEdit = {})
  }.toImmutableList(),
  isEditing = isEditing,
  onToggleEditing = {},
  onAddLabel = {}
)

private fun nameModel(
  name: String,
  isNewLabel: Boolean,
  canSave: Boolean,
  errorText: String? = null,
) = CoinLabelNameBodyModel(
  name = name,
  isNewLabel = isNewLabel,
  canSave = canSave,
  isSaving = false,
  errorText = errorText,
  onNameChange = {},
  onSave = {},
  onDelete = {},
  onClose = {}
)
