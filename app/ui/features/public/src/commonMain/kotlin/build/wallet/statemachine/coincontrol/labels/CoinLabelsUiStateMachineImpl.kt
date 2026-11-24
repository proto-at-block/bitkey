package build.wallet.statemachine.coincontrol.labels

import androidx.compose.runtime.*
import build.wallet.bitcoin.metadata.CoinControlGate
import build.wallet.bitcoin.metadata.UtxoLabel
import build.wallet.bitcoin.metadata.UtxoLabelId
import build.wallet.bitcoin.metadata.UtxoMetadataService
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logError
import build.wallet.statemachine.coincontrol.labels.CoinLabelsUiStateMachineImpl.SheetState.ConfirmingDelete
import build.wallet.statemachine.coincontrol.labels.CoinLabelsUiStateMachineImpl.SheetState.EnteringName
import build.wallet.statemachine.core.ButtonDataModel
import build.wallet.statemachine.core.ErrorData
import build.wallet.statemachine.core.ErrorFormBodyModel
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.SheetModel
import build.wallet.statemachine.settings.SettingsAppSegment
import com.github.michaelbull.result.mapBoth
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import dev.zacsweers.redacted.annotations.Redacted
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

@BitkeyInject(ActivityScope::class)
class CoinLabelsUiStateMachineImpl(
  private val utxoMetadataService: UtxoMetadataService,
  private val coinControlGate: CoinControlGate,
  private val appCoroutineScope: CoroutineScope,
) : CoinLabelsUiStateMachine {
  @Composable
  override fun model(props: CoinLabelsUiProps): ScreenModel {
    // `null` until known, which doesn't leave the screen.
    val coinControlOn by remember { coinControlGate.isOn() }.collectAsState(initial = null)
    if (coinControlOn == false) {
      // Callers gate entry on coin control being on; this keeps the screen unreachable if one
      // doesn't.
      LaunchedEffect("coin-control-disabled") { props.onBack() }
      return LoadingBodyModel(id = CoinLabelsEventTrackerScreenId.COIN_LABELS_LOADING)
        .asRootScreen()
    }

    val labelsResult by remember { utxoMetadataService.labels() }
      .collectAsState(initial = null)

    return when (val result = labelsResult) {
      null -> LoadingBodyModel(
        id = CoinLabelsEventTrackerScreenId.COIN_LABELS_LOADING,
        onBack = props.onBack
      ).asRootScreen()
      else -> result.mapBoth(
        success = { labels -> labelsModel(props, labels.toImmutableList()) },
        failure = { error -> loadErrorModel(props, error) }
      )
    }
  }

  @Composable
  private fun labelsModel(
    props: CoinLabelsUiProps,
    labels: ImmutableList<UtxoLabel>,
  ): ScreenModel {
    val scope = rememberStableCoroutineScope()
    var isEditing by remember { mutableStateOf(false) }
    val sheetStateHolder = remember { mutableStateOf<SheetState?>(null) }
    val sheetState by sheetStateHolder
    val latestLabels by rememberUpdatedState(labels)
    val sheetActions = remember(scope) {
      SheetActions(scope = scope, sheetState = sheetStateHolder, currentLabels = { latestLabels })
    }

    // Leave edit mode once the last label is gone, so the next label added starts in the list.
    LaunchedEffect(labels.isEmpty()) {
      if (labels.isEmpty()) isEditing = false
    }
    // Labels can change underneath an open sheet, for example from a backup restore or sync.
    LaunchedEffect(labels) {
      sheetActions.onLabelsChanged(labels)
    }

    val body = CoinLabelsBodyModel(
      onBack = props.onBack,
      labels = labels.map { label ->
        CoinLabelRowModel(
          id = label.id.value,
          name = label.name,
          onEdit = { sheetActions.open(labelId = label.id, name = label.name) }
        )
      }.toImmutableList(),
      isEditing = isEditing && labels.isNotEmpty(),
      onToggleEditing = { isEditing = !isEditing },
      onAddLabel = { sheetActions.open(labelId = null, name = "") }
    )

    return body.asRootScreen(
      bottomSheetModel = sheetState?.let { state -> sheetModel(state, labels, sheetActions) }
    )
  }

  private fun sheetModel(
    state: SheetState,
    labels: List<UtxoLabel>,
    actions: SheetActions,
  ): SheetModel {
    val sessionId = state.sessionId
    val namesSaving = actions.namesSavingElsewhere(sessionId)
    return when (state) {
      is EnteringName -> SheetModel(
        onClosed = { actions.dismiss(sessionId) },
        body = CoinLabelNameBodyModel(
          name = state.name,
          isNewLabel = state.labelId == null,
          canSave = state.canSave(labels, namesSaving),
          isSaving = state.isSaving,
          errorText = state.errorText ?: state.validationError(labels, namesSaving),
          onNameChange = { name -> actions.changeName(sessionId, name) },
          onSave = { actions.save(sessionId) },
          onDelete = { actions.confirmDelete(sessionId) },
          onClose = { actions.close(sessionId) }
        )
      )
      is ConfirmingDelete -> SheetModel(
        onClosed = { actions.dismiss(sessionId) },
        body = ConfirmDeleteCoinLabelBodyModel(
          labelName = state.labelName,
          isDeleting = state.isDeleting,
          errorText = state.errorText,
          onDelete = { actions.delete(sessionId) },
          onCancel = { actions.cancelDelete(sessionId) }
        )
      )
    }
  }

  /**
   * What the label sheets can do. Actions read the live [sheetState] rather than the state
   * captured in the rendered model, so a second tap or keyboard Done before recomposition sees a
   * save already in flight. Each action names the sheet session it came from and does nothing
   * once that sheet has been closed or replaced, and a save or delete applies its result only
   * while its own sheet is still open.
   *
   * Saves and deletes run in [appCoroutineScope], so one already accepted finishes even if the
   * customer dismisses its sheet or leaves the screen; the screen only waits for the result. The
   * name a save is writing stays taken for other sheets until it fails or the label list catches
   * up with it.
   */
  private inner class SheetActions(
    private val scope: CoroutineScope,
    private val sheetState: MutableState<SheetState?>,
    private val currentLabels: () -> List<UtxoLabel>,
  ) {
    private var lastSessionId = 0

    /** Names being saved, by the session saving them. */
    private val reservations = mutableStateMapOf<Int, NameReservation>()

    /** Every label the list has shown, so a saved label missing from it now is known deleted. */
    private val seenLabelIds = mutableSetOf<UtxoLabelId>()

    fun namesSavingElsewhere(sessionId: Int): Collection<String> =
      reservations.filterKeys { it != sessionId }.values.map { it.name }

    /** Brings the reservations and the open sheet up to date with [labels]. */
    fun onLabelsChanged(labels: List<UtxoLabel>) {
      labels.mapTo(seenLabelIds) { it.id }
      reservations
        .filterValues { it.isSettledIn(labels, seenLabelIds) }
        .keys
        .forEach { reservations.remove(it) }

      val state = sheetState.value ?: return
      val labelId = state.labelId ?: return
      val label = labels.firstOrNull { it.id == labelId }
      if (label == null) {
        // Close a sheet whose label was deleted, for example by a restore from another device. A
        // label just created from this sheet may not be listed yet.
        if (labelId in seenLabelIds) sheetState.value = null
      } else if (state is EnteringName && !state.isEdited && !state.isSaving) {
        // Show a name synced from another device in a sheet the customer hasn't edited.
        if (state.name != label.name) sheetState.value = state.copy(name = label.name)
      }
    }

    private fun live(sessionId: Int): SheetState? =
      sheetState.value?.takeIf { it.sessionId == sessionId }

    fun open(
      labelId: UtxoLabelId?,
      name: String,
    ) {
      lastSessionId += 1
      sheetState.value = EnteringName(sessionId = lastSessionId, labelId = labelId, name = name)
    }

    fun changeName(
      sessionId: Int,
      name: String,
    ) {
      val state = live(sessionId) as? EnteringName ?: return
      // Edits made while saving are kept, so a retry after a failure saves the name shown.
      sheetState.value = state.copy(name = name, isEdited = true, errorText = null)
    }

    /**
     * Creates the label, or renames it while keeping its other settings. Saving an existing
     * label without a change to its name just closes the sheet, so an untouched sheet never
     * writes back a name that another device has since changed.
     */
    fun save(sessionId: Int) {
      val state = live(sessionId) as? EnteringName ?: return
      val labels = currentLabels()
      if (state.isSaving || !state.canSave(labels, namesSavingElsewhere(sessionId))) return
      if ((state.labelId != null && !state.isEdited) || state.isUnchanged(labels)) {
        sheetState.value = null
        return
      }
      val existing = state.labelId?.let { id -> labels.firstOrNull { it.id == id } }
      sheetState.value = state.copy(isSaving = true, errorText = null)
      reservations[sessionId] = NameReservation(name = state.name.trim())
      scope.launch {
        val result = appCoroutineScope.async {
          when (existing) {
            null -> utxoMetadataService.createLabel(name = state.name)
            else -> utxoMetadataService.updateLabel(
              labelId = existing.id,
              name = state.name,
              inheritsToChange = existing.inheritsToChange
            )
          }
        }.await()
        result
          .onSuccess { saved -> settleReservation(sessionId, saved) }
          .onFailure { reservations.remove(sessionId) }
        val saving = (live(sessionId) as? EnteringName)?.takeIf { it.isSaving } ?: return@launch
        result
          .onSuccess { saved ->
            sheetState.value = when (saving.name) {
              state.name -> null
              // The customer kept typing while it saved. Keep the sheet open on the saved label,
              // so the name they typed can still be saved.
              else -> saving.copy(labelId = saved.id, isSaving = false)
            }
          }
          .onFailure { error ->
            logError(throwable = error) { "Failed to save coin label" }
            sheetState.value = saving.copy(
              isSaving = false,
              errorText = "Couldn't save label. Please try again."
            )
          }
      }
    }

    /**
     * Keeps the session's name reserved until the label list shows [saved], or releases it now if
     * the list already does.
     */
    private fun settleReservation(
      sessionId: Int,
      saved: UtxoLabel,
    ) {
      val reservation = reservations[sessionId]?.withSaved(saved) ?: return
      if (reservation.isSettledIn(currentLabels(), seenLabelIds)) {
        reservations.remove(sessionId)
      } else {
        reservations[sessionId] = reservation
      }
    }

    fun confirmDelete(sessionId: Int) {
      val state = live(sessionId) as? EnteringName ?: return
      if (state.isSaving) return
      val label = currentLabels().firstOrNull { it.id == state.labelId } ?: return
      sheetState.value = ConfirmingDelete(
        sessionId = sessionId,
        labelId = label.id,
        labelName = label.name,
        editing = state
      )
    }

    fun delete(sessionId: Int) {
      val state = live(sessionId) as? ConfirmingDelete ?: return
      if (state.isDeleting) return
      sheetState.value = state.copy(isDeleting = true, errorText = null)
      scope.launch {
        val result = appCoroutineScope.async { utxoMetadataService.deleteLabel(state.labelId) }
          .await()
        val deleting = (live(sessionId) as? ConfirmingDelete)?.takeIf { it.isDeleting }
          ?: return@launch
        result
          .onSuccess { sheetState.value = null }
          .onFailure { error ->
            logError(throwable = error) { "Failed to delete coin label" }
            sheetState.value = deleting.copy(
              isDeleting = false,
              errorText = "Couldn't delete label. Please try again."
            )
          }
      }
    }

    fun cancelDelete(sessionId: Int) {
      val state = live(sessionId) as? ConfirmingDelete ?: return
      if (!state.isDeleting) sheetState.value = state.editing
    }

    /** The sheet's own close action, which waits for a save or delete to finish. */
    fun close(sessionId: Int) {
      val state = live(sessionId) ?: return
      if (!state.isPending) sheetState.value = null
    }

    /**
     * The sheet was swiped away, tapped outside or closed with system back. It's already hidden
     * by then, so this clears it even mid-save; the save or delete then finds its sheet gone and
     * leaves the screen alone.
     */
    fun dismiss(sessionId: Int) {
      if (live(sessionId) != null) sheetState.value = null
    }
  }

  private fun loadErrorModel(
    props: CoinLabelsUiProps,
    error: UtxoMetadataServiceError,
  ): ScreenModel =
    ErrorFormBodyModel(
      title = "We couldn't load your labels",
      subline = "Go back and try again.",
      primaryButton = ButtonDataModel(text = "Go Back", onClick = props.onBack),
      eventTrackerScreenId = CoinLabelsEventTrackerScreenId.COIN_LABELS_LOAD_ERROR,
      errorData = ErrorData(
        segment = SettingsAppSegment.CoinLabels,
        actionDescription = "Loading coin labels",
        cause = error
      )
    ).asRootScreen()

  /**
   * A name kept taken while a save of it is in flight, and after it succeeds until the label list
   * catches up. [saved] is the label as saved, once the save succeeds.
   */
  private data class NameReservation(
    @Redacted val name: String,
    val saved: UtxoLabel? = null,
  ) {
    fun withSaved(label: UtxoLabel) = copy(saved = label)

    /**
     * Whether [labels] reflect the finished save: they show the saved label or a later change to
     * it, or the label is gone after having been shown, per [seenLabelIds], so it was deleted.
     * A label not shown yet is still on its way to the list.
     */
    fun isSettledIn(
      labels: List<UtxoLabel>,
      seenLabelIds: Set<UtxoLabelId>,
    ): Boolean {
      val saved = saved ?: return false
      val current = labels.firstOrNull { it.id == saved.id } ?: return saved.id in seenLabelIds
      return current.updatedAt >= saved.updatedAt
    }
  }

  private sealed interface SheetState {
    /**
     * Identifies one opening of a sheet, from tapping a label or Add until it closes. The delete
     * confirmation shares the session of the sheet it came from.
     */
    val sessionId: Int

    /** The label this sheet is for, or `null` while naming a new one. */
    val labelId: UtxoLabelId?

    /** Whether a save or delete is in flight. */
    val isPending: Boolean

    /**
     * Naming a new label when [labelId] is `null`, otherwise renaming that label.
     */
    data class EnteringName(
      override val sessionId: Int,
      override val labelId: UtxoLabelId?,
      @Redacted val name: String,
      val isEdited: Boolean = false,
      val isSaving: Boolean = false,
      val errorText: String? = null,
    ) : SheetState {
      override val isPending: Boolean get() = isSaving

      private val normalizedName: String get() = name.trim()

      /**
       * Why the name can't be saved as typed, shown under the field. [namesSaving] are names
       * other sheets are still saving.
       */
      fun validationError(
        labels: List<UtxoLabel>,
        namesSaving: Collection<String>,
      ): String? =
        when {
          isTaken(labels, namesSaving) -> "You already have a label with this name."
          else -> null
        }

      fun canSave(
        labels: List<UtxoLabel>,
        namesSaving: Collection<String>,
      ): Boolean =
        normalizedName.isNotEmpty() &&
          !isTaken(labels, namesSaving) &&
          (labelId == null || labels.any { it.id == labelId })

      /** Whether this renames [labels]' copy of the label to the name it already has. */
      fun isUnchanged(labels: List<UtxoLabel>): Boolean =
        labelId != null && labels.any { it.id == labelId && it.name == normalizedName }

      private fun isTaken(
        labels: List<UtxoLabel>,
        namesSaving: Collection<String>,
      ): Boolean =
        labels.any { it.id != labelId && it.name.equals(normalizedName, ignoreCase = true) } ||
          namesSaving.any { it.equals(normalizedName, ignoreCase = true) }
    }

    /**
     * Confirming deleting a label. [editing] is the sheet to return to when the customer cancels.
     */
    data class ConfirmingDelete(
      override val sessionId: Int,
      override val labelId: UtxoLabelId,
      @Redacted val labelName: String,
      val editing: EnteringName,
      val isDeleting: Boolean = false,
      val errorText: String? = null,
    ) : SheetState {
      override val isPending: Boolean get() = isDeleting
    }
  }
}
