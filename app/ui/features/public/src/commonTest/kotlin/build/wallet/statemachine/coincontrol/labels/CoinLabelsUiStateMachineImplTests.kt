package build.wallet.statemachine.coincontrol.labels

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.plusAssign
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.metadata.CoinControlGateFake
import build.wallet.bitcoin.metadata.UtxoLabel
import build.wallet.bitcoin.metadata.UtxoLabelId
import build.wallet.bitcoin.metadata.UtxoMetadataService
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.metadata.UtxoMetadataServiceFake
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.turbines
import build.wallet.db.DbQueryError
import build.wallet.statemachine.coincontrol.labels.CoinLabelsEventTrackerScreenId.COIN_LABELS_LOAD_ERROR
import build.wallet.statemachine.core.BodyModel
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.statemachine.ui.clickSecondaryButton
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListItemModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.TestScope
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first

class CoinLabelsUiStateMachineImplTests : FunSpec({
  val utxoMetadataService = UtxoMetadataServiceFake()
  val coinControlGate = CoinControlGateFake()
  val gatedService = GatedUtxoMetadataService(utxoMetadataService)

  fun TestScope.stateMachine(service: UtxoMetadataService = utxoMetadataService) =
    CoinLabelsUiStateMachineImpl(
      utxoMetadataService = service,
      coinControlGate = coinControlGate,
      appCoroutineScope = createBackgroundScope()
    )

  val onBackCalls = turbines.create<Unit>("on back calls")
  val props = CoinLabelsUiProps(onBack = { onBackCalls += Unit })

  beforeTest {
    utxoMetadataService.reset()
    gatedService.reset()
    coinControlGate.reset()
  }

  test("shows the empty state when there are no labels") {
    stateMachine().test(props) {
      awaitLabels {
        rows().map { it.title }.shouldContainExactly("No labels yet")
        rows().single().onClick.shouldBeNull()
        listGroup().header.shouldBe("0 labels")
        toolbar?.trailingAccessory.shouldBeNull()
        primaryButton?.text.shouldBe("Add new label")
      }
    }
  }

  test("lists labels in creation order, without tap targets outside edit mode") {
    utxoMetadataService.createLabel("Savings")
    utxoMetadataService.createLabel("Exchange")

    stateMachine().test(props) {
      awaitLabels(matching = { it.labels.size == 2 }) {
        rows().map { it.title }.shouldContainExactly("Savings", "Exchange")
        rows().map { it.onClick }.shouldContainExactly(null, null)
        listGroup().header.shouldBe("2 labels")
        editToggle().text.shouldBe("Edit")
        editToggle().leadingIcon.shouldBeNull()
        isEditing.shouldBe(false)
      }
    }
  }

  test("Done closes the screen outside edit mode") {
    utxoMetadataService.createLabel("Savings")

    stateMachine().test(props) {
      awaitLabels(matching = { it.labels.isNotEmpty() }) {
        primaryButton?.text.shouldBe("Done")
        clickPrimaryButton()
      }
      onBackCalls.awaitItem()
    }
  }

  test("the edit toggle switches rows to open the label") {
    utxoMetadataService.createLabel("Savings")

    stateMachine().test(props) {
      awaitLabels(matching = { it.labels.isNotEmpty() }) { editToggle().onClick() }
      awaitLabels(matching = { it.isEditing }) {
        editToggle().text.shouldBe("Done")
        editToggle().leadingIcon.shouldBe(Icon.Check)
        primaryButton?.text.shouldBe("Add new label")
        rows().single().onClick.shouldNotBeNull()
        editToggle().onClick()
      }
      awaitLabels(matching = { !it.isEditing }) {
        rows().single().onClick.shouldBeNull()
      }
    }
  }

  test("entering and leaving edit mode animates the buttons and chevrons") {
    utxoMetadataService.createLabel("Savings")

    stateMachine().test(props) {
      awaitLabels(matching = { it.labels.isNotEmpty() }) {
        editToggle().animateContentChanges.shouldBe(true)
        primaryButton?.animateContentChanges.shouldBe(true)
        rows().single().animateTrailingAccessory.shouldBe(true)
        editToggle().onClick()
      }
      awaitLabels(matching = { it.isEditing }) {
        editToggle().animateContentChanges.shouldBe(true)
        primaryButton?.animateContentChanges.shouldBe(true)
        rows().single().animateTrailingAccessory.shouldBe(true)
      }
    }
  }

  test("adds a label") {
    stateMachine().test(props) {
      awaitLabels { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> {
        isNewLabel.shouldBe(true)
        header?.headline.shouldBe("Add new label")
        secondaryButton.shouldBeNull()
        primaryButton?.isEnabled.shouldBe(false)
        onNameChange("  Savings ")
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "  Savings " }) {
        clickPrimaryButton()
      }
      awaitLabels(matching = { it.labels.isNotEmpty() }, screen = { it.bottomSheetModel == null }) {
        rows().map { it.title }.shouldContainExactly("Savings")
      }
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.map { it.name }.shouldContainExactly("Savings")
  }

  test("doesn't save a name another label already has") {
    utxoMetadataService.createLabel("Savings")

    stateMachine().test(props) {
      awaitLabels(matching = { it.labels.isNotEmpty() }) { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> { onNameChange("savings") }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "savings" }) {
        errorText.shouldBe("You already have a label with this name.")
        primaryButton?.isEnabled.shouldBe(false)
      }
    }
  }

  test("renames a label and keeps its other settings") {
    val label = utxoMetadataService.createLabel("Savings", inheritsToChange = false).value

    stateMachine().test(props) {
      openLabel("Savings")
      awaitSheet<CoinLabelNameBodyModel> {
        isNewLabel.shouldBe(false)
        name.shouldBe("Savings")
        header?.headline.shouldBe("Edit label")
        primaryButton?.text.shouldBe("Done")
        onNameChange("Long-term savings")
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Long-term savings" }) {
        clickPrimaryButton()
      }
      awaitLabels(
        matching = { it.labels.singleOrNull()?.name == "Long-term savings" },
        screen = { it.bottomSheetModel == null }
      )
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    val renamed = utxoMetadataService.labels().first().value.single()
    renamed.id.shouldBe(label.id)
    renamed.inheritsToChange.shouldBe(false)
  }

  test("Done without changes closes the label without saving") {
    utxoMetadataService.createLabel("Savings")

    stateMachine().test(props) {
      openLabel("Savings")
      awaitSheet<CoinLabelNameBodyModel> {
        primaryButton?.isEnabled.shouldBe(true)
        // Trailing spaces are trimmed, so this is still the same name.
        onNameChange("Savings ")
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings " }) {
        clickPrimaryButton()
      }
      awaitLabels(matching = { it.isEditing }, screen = { it.bottomSheetModel == null }) {
        rows().map { it.title }.shouldContainExactly("Savings")
      }
    }

    utxoMetadataService.labels().first().value.map { it.name }.shouldContainExactly("Savings")
  }

  test("deleting a label asks for confirmation and removes it from every coin") {
    val savings = utxoMetadataService.createLabel("Savings").value
    utxoMetadataService.createLabel("Exchange")
    utxoMetadataService.utxos.value = listOf(coin(vout = 0u), coin(vout = 1u))
    listOf(coin(vout = 0u), coin(vout = 1u)).forEach {
      utxoMetadataService.setLabels(it.outPoint.toWalletUtxoOutPoint(), setOf(savings.id))
    }
    utxoMetadataService.walletUtxos().first().value.shouldNotBeNull()
      .all.forEach { coin -> coin.labels.map { it.name }.shouldContainExactly("Savings") }

    stateMachine().test(props) {
      openLabel("Savings")
      awaitSheet<CoinLabelNameBodyModel> { clickSecondaryButton() }
      awaitSheet<ConfirmDeleteCoinLabelBodyModel> {
        header?.headline.shouldBe("Delete label")
        header?.sublineModel?.string.shouldBe(
          "Are you sure you want to delete the Savings label? It will be removed from all UTXOs."
        )
        // Cancel goes back to the label without deleting it.
        clickSecondaryButton()
      }
      awaitSheet<CoinLabelNameBodyModel> { clickSecondaryButton() }
      awaitSheet<ConfirmDeleteCoinLabelBodyModel> { clickPrimaryButton() }
      awaitLabels(
        matching = { it.labels.size == 1 },
        screen = { it.bottomSheetModel == null }
      ) {
        rows().map { it.title }.shouldContainExactly("Exchange")
        isEditing.shouldBe(true)
      }
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.walletUtxos().first().value.shouldNotBeNull()
      .all.forEach { it.labels.shouldBeEmpty() }
  }

  test("leaves edit mode after deleting the last label") {
    utxoMetadataService.createLabel("Savings")

    stateMachine().test(props) {
      openLabel("Savings")
      awaitSheet<CoinLabelNameBodyModel> { clickSecondaryButton() }
      awaitSheet<ConfirmDeleteCoinLabelBodyModel> { clickPrimaryButton() }
      awaitLabels(matching = { it.labels.isEmpty() && !it.isEditing }) {
        rows().map { it.title }.shouldContainExactly("No labels yet")
        toolbar?.trailingAccessory.shouldBeNull()
      }
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("keeps the sheet open with an error when saving fails") {
    stateMachine().test(props) {
      awaitLabels { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> { onNameChange("Savings") }
      utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings" }) {
        clickPrimaryButton()
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.errorText != null }) {
        errorText.shouldBe("Couldn't save label. Please try again.")
        name.shouldBe("Savings")
        primaryButton?.isEnabled.shouldBe(true)
      }
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.shouldBeEmpty()
  }

  test("keeps the confirmation open with an error when deleting fails") {
    utxoMetadataService.createLabel("Savings")

    stateMachine().test(props) {
      openLabel("Savings")
      awaitSheet<CoinLabelNameBodyModel> { clickSecondaryButton() }
      utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount
      awaitSheet<ConfirmDeleteCoinLabelBodyModel> { clickPrimaryButton() }
      awaitSheet<ConfirmDeleteCoinLabelBodyModel>(matching = { it.errorText != null }) {
        errorText.shouldBe("Couldn't delete label. Please try again.")
      }
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.map { it.name }.shouldContainExactly("Savings")
  }

  test("closes the sheet when its label is deleted elsewhere") {
    val savings = utxoMetadataService.createLabel("Savings").value

    stateMachine().test(props) {
      openLabel("Savings")
      awaitSheet<CoinLabelNameBodyModel>()
      utxoMetadataService.deleteLabel(savings.id)
      awaitLabels(matching = { it.labels.isEmpty() }, screen = { it.bottomSheetModel == null })
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("saves once when Save is tapped again before the sheet updates") {
    stateMachine(gatedService).test(props) {
      awaitLabels { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> { onNameChange("Savings") }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings" }) {
        clickPrimaryButton()
        clickPrimaryButton()
      }
      gatedService.release()
      awaitLabels(matching = { it.labels.isNotEmpty() }, screen = { it.bottomSheetModel == null })
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.map { it.name }.shouldContainExactly("Savings")
  }

  test("a save that finishes after its sheet is dismissed leaves the next sheet open") {
    stateMachine(gatedService).test(props) {
      awaitLabels { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> { onNameChange("Savings") }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings" }) {
        clickPrimaryButton()
      }
      val saving = awaitUntil { screen ->
        (screen.bottomSheetModel?.body as? CoinLabelNameBodyModel)?.isSaving == true
      }
      saving.bottomSheetModel.shouldNotBeNull().onClosed()
      awaitLabels(screen = { it.bottomSheetModel == null }) { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name.isEmpty() && !it.isSaving }) {
        onNameChange("Taxes")
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Taxes" })
      gatedService.release()
      val saved = awaitUntil { screen ->
        (screen.body as? CoinLabelsBodyModel)?.labels?.isNotEmpty() == true
      }
      saved.bottomSheetModel?.body
        .shouldBeInstanceOf<CoinLabelNameBodyModel>()
        .name.shouldBe("Taxes")
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.map { it.name }.shouldContainExactly("Savings")
  }

  test("keeps edits made while saving when the save fails") {
    stateMachine(gatedService).test(props) {
      awaitLabels { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> { onNameChange("Savings") }
      utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings" }) {
        clickPrimaryButton()
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.isSaving }) { onNameChange("Taxes") }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Taxes" }) {
        isSaving.shouldBe(true)
      }
      gatedService.release()
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.errorText != null }) {
        errorText.shouldBe("Couldn't save label. Please try again.")
        name.shouldBe("Taxes")
        isSaving.shouldBe(false)
      }
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.shouldBeEmpty()
  }

  test("keeps the sheet open on the saved label when the name changes while saving") {
    stateMachine(gatedService).test(props) {
      awaitLabels { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> { onNameChange("Savings") }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings" }) {
        clickPrimaryButton()
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.isSaving }) { onNameChange("Taxes") }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Taxes" })
      gatedService.release()
      awaitSheet<CoinLabelNameBodyModel>(matching = { !it.isSaving && !it.isNewLabel }) {
        name.shouldBe("Taxes")
        errorText.shouldBeNull()
      }
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.map { it.name }.shouldContainExactly("Savings")
  }

  test("a name still saving from a dismissed sheet counts as taken") {
    stateMachine(gatedService).test(props) {
      awaitLabels { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> { onNameChange("Savings") }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings" }) {
        clickPrimaryButton()
      }
      val saving = awaitUntil { screen ->
        (screen.bottomSheetModel?.body as? CoinLabelNameBodyModel)?.isSaving == true
      }
      saving.bottomSheetModel.shouldNotBeNull().onClosed()
      awaitLabels(screen = { it.bottomSheetModel == null }) { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name.isEmpty() && !it.isSaving }) {
        onNameChange("savings")
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "savings" }) {
        errorText.shouldBe("You already have a label with this name.")
        primaryButton?.isEnabled.shouldBe(false)
      }
      gatedService.release()
      awaitLabels(matching = { it.labels.isNotEmpty() })
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.map { it.name }.shouldContainExactly("Savings")
  }

  test("an untouched sheet picks up a name synced from another device") {
    val savings = utxoMetadataService.createLabel("Savings").value

    stateMachine().test(props) {
      openLabel("Savings")
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings" })
      utxoMetadataService.updateLabel(
        labelId = savings.id,
        name = "Taxes",
        inheritsToChange = savings.inheritsToChange
      )
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Taxes" }) {
        clickPrimaryButton()
      }
      awaitLabels(screen = { it.bottomSheetModel == null }) {
        rows().map { it.title }.shouldContainExactly("Taxes")
      }
      // The async result can recompose once more after the model awaited above.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.labels().first().value.map { it.name }.shouldContainExactly("Taxes")
  }

  test("a save already accepted finishes after leaving the screen") {
    stateMachine(gatedService).test(props) {
      awaitLabels { onAddLabel() }
      awaitSheet<CoinLabelNameBodyModel> { onNameChange("Savings") }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.name == "Savings" }) {
        clickPrimaryButton()
      }
      awaitSheet<CoinLabelNameBodyModel>(matching = { it.isSaving })
      cancelAndIgnoreRemainingEvents()
    }

    gatedService.release()
    utxoMetadataService.labels().first { it.value.isNotEmpty() }
      .value.map { it.name }.shouldContainExactly("Savings")
  }

  test("shows an error when labels can't be loaded") {
    utxoMetadataService.readError =
      UtxoMetadataServiceError.PersistenceFailed(DbQueryError(cause = null))

    stateMachine().test(props) {
      awaitUntilBody<FormBodyModel>(id = COIN_LABELS_LOAD_ERROR) {
        clickPrimaryButton()
      }
      onBackCalls.awaitItem()
    }
  }

  test("goes back when coin control is off, as with the Settings switch off") {
    coinControlGate.on.value = false

    stateMachine().test(props) {
      // Leaving runs from an effect, so it's awaited while the screen is still composed.
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }
})

private fun coin(vout: UInt) =
  BdkUtxo(
    outPoint = BdkOutPoint(txid = "a".repeat(64), vout = vout),
    txOut = BdkTxOut(value = 10_000UL, scriptPubkey = BdkScriptMock()),
    isSpent = false
  )

private fun CoinLabelsBodyModel.listGroup(): ListGroupModel =
  mainContentList.filterIsInstance<FormMainContentModel.ListGroup>().single().listGroupModel

private fun CoinLabelsBodyModel.rows(): List<ListItemModel> = listGroup().items

private fun CoinLabelsBodyModel.editToggle() =
  toolbar?.trailingAccessory
    .shouldBeInstanceOf<ToolbarAccessoryModel.ButtonAccessory>()
    .model

private suspend fun ReceiveTurbine<ScreenModel>.awaitLabels(
  matching: (CoinLabelsBodyModel) -> Boolean = { true },
  screen: (ScreenModel) -> Boolean = { true },
  validate: CoinLabelsBodyModel.() -> Unit = {},
) {
  val model = awaitUntil { screenModel ->
    val body = screenModel.body
    body is CoinLabelsBodyModel && matching(body) && screen(screenModel)
  }
  (model.body as CoinLabelsBodyModel).validate()
}

private suspend inline fun <reified T : BodyModel> ReceiveTurbine<ScreenModel>.awaitSheet(
  crossinline matching: (T) -> Boolean = { true },
  validate: T.() -> Unit = {},
) {
  val model = awaitUntil { screen ->
    val sheet = screen.bottomSheetModel?.body
    sheet is T && matching(sheet)
  }
  (model.bottomSheetModel?.body as T).validate()
}

/** Turns on edit mode and opens the label named [name]. */
private suspend fun ReceiveTurbine<ScreenModel>.openLabel(name: String) {
  awaitLabels(matching = { model -> model.labels.any { it.name == name } }) {
    editToggle().onClick()
  }
  awaitLabels(matching = { it.isEditing }) {
    rows().first { it.title == name }.onClick.shouldNotBeNull().invoke()
  }
}

/**
 * Holds label creates, renames and deletes until [release], to check what the screen does while
 * one is in flight.
 */
private class GatedUtxoMetadataService(
  private val delegate: UtxoMetadataServiceFake,
) : UtxoMetadataService by delegate {
  private var gate = CompletableDeferred<Unit>()

  fun release() {
    gate.complete(Unit)
  }

  fun reset() {
    gate = CompletableDeferred()
  }

  override suspend fun createLabel(
    name: String,
    inheritsToChange: Boolean,
  ): Result<UtxoLabel, UtxoMetadataServiceError> {
    gate.await()
    return delegate.createLabel(name, inheritsToChange)
  }

  override suspend fun updateLabel(
    labelId: UtxoLabelId,
    name: String,
    inheritsToChange: Boolean,
  ): Result<UtxoLabel, UtxoMetadataServiceError> {
    gate.await()
    return delegate.updateLabel(labelId, name, inheritsToChange)
  }

  override suspend fun deleteLabel(labelId: UtxoLabelId): Result<Unit, UtxoMetadataServiceError> {
    gate.await()
    return delegate.deleteLabel(labelId)
  }
}
