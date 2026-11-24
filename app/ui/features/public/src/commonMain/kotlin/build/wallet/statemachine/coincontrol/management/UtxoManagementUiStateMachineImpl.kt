package build.wallet.statemachine.coincontrol.management

import androidx.compose.runtime.*
import build.wallet.availability.AppFunctionalityService
import build.wallet.availability.FunctionalityFeatureStates.FeatureState.Available
import build.wallet.bitcoin.metadata.CoinControlPreference
import build.wallet.bitcoin.metadata.UtxoMetadataService
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.coroutines.withTimeoutResult
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.statemachine.coincontrol.list.CoinListUiProps
import build.wallet.statemachine.coincontrol.list.CoinListUiStateMachine
import build.wallet.statemachine.coincontrol.management.UtxoManagementEventTrackerScreenId.UTXO_MANAGEMENT_LOADING
import build.wallet.statemachine.coincontrol.management.UtxoManagementEventTrackerScreenId.UTXO_MANAGEMENT_UPDATE_ERROR
import build.wallet.statemachine.core.ButtonDataModel
import build.wallet.statemachine.core.ErrorData
import build.wallet.statemachine.core.ErrorFormBottomSheetModel
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.SheetModel
import build.wallet.statemachine.settings.SettingsAppSegment
import build.wallet.statemachine.utxo.UtxoConsolidationProps
import build.wallet.statemachine.utxo.UtxoConsolidationUiStateMachine
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.mapBoth
import com.github.michaelbull.result.onFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

@BitkeyInject(ActivityScope::class)
class UtxoManagementUiStateMachineImpl(
  private val coinControlFeatureFlag: CoinControlFeatureFlag,
  private val coinControlPreference: CoinControlPreference,
  private val utxoMetadataService: UtxoMetadataService,
  private val utxoConsolidationUiStateMachine: UtxoConsolidationUiStateMachine,
  private val coinListUiStateMachine: CoinListUiStateMachine,
  private val appFunctionalityService: AppFunctionalityService,
) : UtxoManagementUiStateMachine {
  @Composable
  override fun model(props: UtxoManagementUiProps): ScreenModel {
    // Kept above every early return, so a save keeps going while consolidation or the coin list
    // shows, or after the flag turns off.
    val scope = rememberStableCoroutineScope()
    val state = remember { UtxoManagementState(scope) }
    val coinControlFlag by remember { coinControlFeatureFlag.flagValue() }.collectAsState()
    val isFlagOff = !coinControlFlag.isEnabled()
    LeaveWhenDone(state = state, isFlagOff = isFlagOff, onBack = props.onBack)

    val savedEnabled by remember { coinControlPreference.isEnabled() }
      .collectAsState(initial = null)
    val walletUtxosResult by remember { utxoMetadataService.walletUtxos() }
      .collectAsState(initial = Ok<WalletUtxos?>(null))
    val labelsResult by remember { utxoMetadataService.labels() }.collectAsState(initial = null)
    val lockedOutPointsResult by remember { utxoMetadataService.frozenOutPoints() }
      .collectAsState(initial = null)
    // Settings shows this screen whenever sending works, so locks can be undone, but consolidating
    // needs more, such as in Emergency Exit Mode, where only consolidation is unavailable.
    val appFunctionalityStatus by remember { appFunctionalityService.status }.collectAsState()
    val isConsolidationAvailable =
      appFunctionalityStatus.featureStates.utxoConsolidation == Available

    when (state.screen) {
      Screen.Consolidation -> return utxoConsolidationUiStateMachine.model(
        UtxoConsolidationProps(
          account = props.account,
          onConsolidationSuccess = props.onConsolidationSuccess,
          onBack = { state.screen = Screen.Management }
        )
      )
      // The coin list leaves on its own when the flag turns off, once any open coin is saved.
      Screen.Coins -> return coinListUiStateMachine.model(
        CoinListUiProps(onBack = { state.screen = Screen.Management })
      )
      Screen.Management -> Unit
    }

    val sheet = state.overlay?.let { state.sheetModel(it) }
    val enabled = shownEnabled(
      savedEnabled = savedEnabled,
      lockedOutPointsResult = lockedOutPointsResult
    )
    if (isFlagOff || enabled == null) {
      return LoadingBodyModel(id = UTXO_MANAGEMENT_LOADING, onBack = state::leave)
        .asRootScreen(bottomSheetModel = sheet)
    }

    val walletUtxos = walletUtxosResult.get()
    return UtxoManagementBodyModel(
      onBack = state::leave,
      // Not while a change saves: consolidation can leave Settings, which would cancel it.
      onStartConsolidation = {
        if (isConsolidationAvailable && !state.isSaving) state.screen = Screen.Consolidation
      },
      isConsolidationAvailable = isConsolidationAvailable,
      isCoinControlEnabled = state.pendingEnabled ?: enabled,
      isCoinControlUpdating = state.isSaving,
      onCoinControlChange = { checked ->
        if (checked) {
          state.enable()
        } else {
          state.disable(lockedCount = walletUtxos?.all?.count { it.isFrozen })
        }
      },
      // Only once coin control is saved as on, and while nothing saves, so a coin can't be locked
      // behind a change that then fails.
      showsCoinControlRows = enabled && !state.isSaving,
      coinCountText = walletUtxos?.all?.size?.toString(),
      labelCountText = labelsResult?.get()?.size?.toString(),
      onShowCoins = { if (!state.isSaving) state.screen = Screen.Coins },
      onShowLabels = props.onShowLabels
    ).asRootScreen(bottomSheetModel = sheet)
  }

  /**
   * Leaves once the customer asked to, or once the flag is off. Nothing leaves while a change
   * saves, so leaving doesn't cancel it. Consolidation and the coin list leave on their own.
   */
  @Composable
  private fun LeaveWhenDone(
    state: UtxoManagementState,
    isFlagOff: Boolean,
    onBack: () -> Unit,
  ) {
    val latestOnBack by rememberUpdatedState(onBack)
    val showsError = state.overlay is Overlay.UpdateFailed
    LaunchedEffect(state.isLeaving, isFlagOff, state.isSaving, showsError, state.screen) {
      // Reads the state as it is now rather than as this composition saw it, since a save can
      // finish before the effect runs.
      if (state.isSaving || state.screen != Screen.Management) return@LaunchedEffect
      // Callers gate entry on the flag; this keeps the screen unreachable if one doesn't. It
      // waits for the customer to dismiss a failed save's error first.
      val leavesForFlag = isFlagOff && state.overlay !is Overlay.UpdateFailed
      if (state.isLeaving || leavesForFlag) state.leaveOnce(latestOnBack)
    }
  }

  /**
   * Whether coin control shows as on, or `null` until that's known. This matches
   * `CoinControlGate`, which the rest of the app checks.
   *
   * The preference is stored only on this device, so after a restore it reads as off while
   * restored locks are still there. Coin control shows as on while any coin is locked, so the
   * customer can still see and unlock them. Locks that can't be read don't hold it on.
   */
  private fun shownEnabled(
    savedEnabled: Boolean?,
    lockedOutPointsResult: Result<Set<WalletUtxoOutPoint>, UtxoMetadataServiceError>?,
  ): Boolean? =
    when (savedEnabled) {
      true -> true
      false -> lockedOutPointsResult?.mapBoth(
        success = { lockedOutPoints -> lockedOutPoints.isNotEmpty() },
        failure = { false }
      )
      null -> null
    }

  private inner class UtxoManagementState(private val scope: CoroutineScope) {
    var screen by mutableStateOf(Screen.Management)
    var overlay by mutableStateOf<Overlay?>(null)

    /**
     * The value being saved, shown on the switch until the preference shows it, or `null` when no
     * change is saving. Only the save clears it: a synced lock can make the switch show on before
     * the save finishes.
     */
    var pendingEnabled by mutableStateOf<Boolean?>(null)

    /**
     * Whether "Unlock all and disable" is running. Kept apart from its sheet, which the system can
     * hide before the unlocking finishes.
     */
    var isUnlockingAll by mutableStateOf(false)
      private set

    /** The customer asked to leave. The screen closes once nothing is saving. */
    var isLeaving by mutableStateOf(false)
      private set

    val isSaving: Boolean get() = pendingEnabled != null || isUnlockingAll

    /**
     * Whether the screen has left. An effect started while saving can run after the save ends,
     * and the next one runs too, so this keeps the screen from leaving twice.
     */
    private var hasLeft = false

    fun leaveOnce(onBack: () -> Unit) {
      if (hasLeft) return
      hasLeft = true
      onBack()
    }

    private val canChange: Boolean get() = !isSaving && overlay == null

    fun leave() {
      isLeaving = true
    }

    fun enable() {
      if (!canChange) return
      pendingEnabled = true
      scope.launch {
        coinControlPreference.set(true)
          .onFailure { error ->
            showError(Overlay.UpdateFailed(failure = UpdateFailure.Enable, error = error))
            return@launch
          }
        finishSaving(enabled = true)
      }
    }

    /**
     * Turns coin control off. [lockedCount] is how many of the wallet's coins showed as locked, or
     * `null` before they loaded. Locked coins ask the customer to unlock them first.
     */
    fun disable(lockedCount: Int?) {
      if (!canChange) return
      if (lockedCount != null && lockedCount > 0) {
        overlay = Overlay.ConfirmingDisable(lockedCount)
        return
      }
      pendingEnabled = false
      scope.launch {
        when (val outcome = turnOff(unlocksWalletCoins = false)) {
          TurnOffOutcome.TurnedOff -> finishSaving(enabled = false)
          is TurnOffOutcome.NeedsConfirmation -> {
            // A coin was locked after the screen last showed the coins.
            pendingEnabled = null
            isLeaving = false
            overlay = Overlay.ConfirmingDisable(outcome.lockedCount)
          }
          is TurnOffOutcome.Failed -> showError(outcome.error)
        }
      }
    }

    fun unlockAllAndDisable() {
      if (overlay !is Overlay.ConfirmingDisable || isUnlockingAll) return
      isUnlockingAll = true
      scope.launch {
        when (val outcome = turnOff(unlocksWalletCoins = true)) {
          TurnOffOutcome.TurnedOff -> {
            finishSaving(enabled = false)
            if (overlay is Overlay.ConfirmingDisable) overlay = null
          }
          // Not returned when the wallet's coins are unlocked too.
          is TurnOffOutcome.NeedsConfirmation -> isUnlockingAll = false
          is TurnOffOutcome.Failed -> showError(outcome.error)
        }
      }
    }

    /** Cancel closes the sheet, unless its coins are already being unlocked. */
    fun cancelDisable() {
      if (overlay is Overlay.ConfirmingDisable && !isUnlockingAll) overlay = null
    }

    /**
     * A sheet reports closing once the system has hidden it, so this only clears [closed], not a
     * newer sheet that replaced it. Unlocking keeps going, and shows an error if it fails.
     */
    fun sheetClosed(closed: Overlay) {
      if (overlay === closed) overlay = null
    }

    /** Waits for the preference to show the saved value, so the switch doesn't jump back. */
    private suspend fun finishSaving(enabled: Boolean) {
      coinControlPreference.isEnabled().first { it == enabled }
      pendingEnabled = null
      isUnlockingAll = false
    }

    /** Shows [error], and keeps the screen open so the customer sees it. */
    private fun showError(error: Overlay.UpdateFailed) {
      pendingEnabled = null
      isUnlockingAll = false
      isLeaving = false
      overlay = error
    }
  }

  /**
   * Unlocks every locked coin, then turns coin control off. Coins that aren't in the wallet right
   * now are unlocked without asking, since their locks come back if the coin does.
   *
   * Background sync can add a lock at any point, so the locks are read again after each unlock,
   * and coin control is only turned off once none are left. Without [unlocksWalletCoins], a
   * locked wallet coin asks the customer to confirm instead of being unlocked.
   */
  private suspend fun turnOff(unlocksWalletCoins: Boolean): TurnOffOutcome {
    // Whether an unlock has saved. Each one saves on its own, so a later failure can't undo it.
    var unlockedAny = false
    fun failed(error: Error) =
      TurnOffOutcome.Failed(
        Overlay.UpdateFailed(
          failure = when {
            !unlocksWalletCoins -> UpdateFailure.Disable
            unlockedAny -> UpdateFailure.UnlockIncomplete
            else -> UpdateFailure.UnlockAll
          },
          error = error
        )
      )

    // One more read than unlocks, so the last unlock is checked too.
    repeat(MAX_UNLOCK_ATTEMPTS + 1) { attempt ->
      val lockedOutPoints = utxoMetadataService.frozenOutPoints().first()
        .getOrElse { error -> return failed(error) }
      if (lockedOutPoints.isEmpty()) {
        // If this fails, the coins stay unlocked and coin control stays on, so turning it off
        // again goes straight through.
        return coinControlPreference.set(false).mapBoth(
          success = { TurnOffOutcome.TurnedOff },
          failure = { error ->
            TurnOffOutcome.Failed(
              Overlay.UpdateFailed(failure = UpdateFailure.Disable, error = error)
            )
          }
        )
      }
      if (!unlocksWalletCoins) {
        val lockedWalletCoins = lockedWalletCoinCount(lockedOutPoints)
          .getOrElse { error -> return failed(error) }
        if (lockedWalletCoins > 0) return TurnOffOutcome.NeedsConfirmation(lockedWalletCoins)
      }
      // The last read only checks the last unlock.
      if (attempt == MAX_UNLOCK_ATTEMPTS) return@repeat
      // The write is all or nothing, so a failure leaves every coin as it was.
      utxoMetadataService.setFrozen(lockedOutPoints, isFrozen = false)
        .onFailure { error -> return failed(error) }
      unlockedAny = true
    }
    return failed(LocksKeptChangingError())
  }

  /**
   * How many of the wallet's coins are in [lockedOutPoints]. Read now rather than taken from the
   * screen, which can lag behind a lock sync just made. Fails if the wallet doesn't load in time,
   * so the customer isn't left waiting with no way out.
   */
  private suspend fun lockedWalletCoinCount(
    lockedOutPoints: Set<WalletUtxoOutPoint>,
  ): Result<Int, Error> {
    val walletUtxos = withTimeoutResult(WALLET_LOAD_TIMEOUT) {
      utxoMetadataService.walletUtxos()
        .first { result ->
          result.mapBoth(success = { utxos -> utxos != null }, failure = { true })
        }
    }
      .getOrElse { cause -> return Err(WalletNotLoadedError(cause)) }
      .getOrElse { error -> return Err(error) }
    return Ok(walletUtxos?.all?.count { coin -> coin.outPoint in lockedOutPoints } ?: 0)
  }

  private fun UtxoManagementState.sheetModel(overlay: Overlay): SheetModel =
    when (overlay) {
      is Overlay.ConfirmingDisable -> SheetModel(
        onClosed = { sheetClosed(overlay) },
        body = DisableCoinControlSheetBodyModel(
          onBack = { cancelDisable() },
          lockedCount = overlay.lockedCount,
          isUnlocking = isUnlockingAll,
          onUnlockAllAndDisable = { unlockAllAndDisable() }
        )
      )
      is Overlay.UpdateFailed -> updateFailedSheetModel(
        failure = overlay.failure,
        error = overlay.error,
        onClose = { sheetClosed(overlay) }
      )
    }

  private fun updateFailedSheetModel(
    failure: UpdateFailure,
    error: Error,
    onClose: () -> Unit,
  ): SheetModel =
    ErrorFormBottomSheetModel(
      title = when (failure) {
        UpdateFailure.Enable -> "We couldn't turn on coin control"
        UpdateFailure.Disable -> "We couldn't turn off coin control"
        UpdateFailure.UnlockAll -> "We couldn't unlock your coins"
        UpdateFailure.UnlockIncomplete -> "We couldn't unlock all your coins"
      },
      subline = when (failure) {
        UpdateFailure.UnlockAll -> "Your coins are still locked and coin control is still on. " +
          "Please try again."
        UpdateFailure.UnlockIncomplete -> "Some of your coins may be unlocked, and coin control " +
          "is still on. Please try again."
        UpdateFailure.Enable, UpdateFailure.Disable -> "Please try again."
      },
      primaryButton = ButtonDataModel(text = "Got it", onClick = onClose),
      eventTrackerScreenId = UTXO_MANAGEMENT_UPDATE_ERROR,
      errorData = ErrorData(
        segment = SettingsAppSegment.CoinControl,
        actionDescription = when (failure) {
          UpdateFailure.Enable -> "Turning coin control on"
          UpdateFailure.Disable -> "Turning coin control off"
          UpdateFailure.UnlockAll, UpdateFailure.UnlockIncomplete ->
            "Unlocking every coin to turn coin control off"
        },
        cause = error
      ),
      onClosed = onClose
    )

  private enum class Screen {
    Management,
    Consolidation,
    Coins,
  }

  private sealed interface Overlay {
    /**
     * The customer turned coin control off with [lockedCount] coins locked, and is asked to unlock
     * them all first.
     */
    data class ConfirmingDisable(val lockedCount: Int) : Overlay

    data class UpdateFailed(
      val failure: UpdateFailure,
      val error: Error,
    ) : Overlay
  }

  private enum class UpdateFailure {
    Enable,
    Disable,

    /** Unlocking failed before any coin was unlocked. */
    UnlockAll,

    /** Unlocking failed after some coins were unlocked. */
    UnlockIncomplete,
  }

  private sealed interface TurnOffOutcome {
    data object TurnedOff : TurnOffOutcome

    /** [lockedCount] of the wallet's coins are locked, so the customer has to confirm. */
    data class NeedsConfirmation(val lockedCount: Int) : TurnOffOutcome

    data class Failed(val error: Overlay.UpdateFailed) : TurnOffOutcome
  }

  /** Background sync kept locking coins while coin control was turning off. */
  private class LocksKeptChangingError : Error("Coins were locked again while unlocking them")

  /** The wallet's coins didn't load in time to check which locks are on them. */
  private class WalletNotLoadedError(cause: Throwable) :
    Error("The wallet's coins didn't load", cause)

  private companion object {
    const val MAX_UNLOCK_ATTEMPTS = 3
    val WALLET_LOAD_TIMEOUT = 10.seconds
  }
}
