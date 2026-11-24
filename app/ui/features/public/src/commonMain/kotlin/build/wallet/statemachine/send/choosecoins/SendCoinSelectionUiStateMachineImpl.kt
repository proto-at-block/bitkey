package build.wallet.statemachine.send.choosecoins

import androidx.compose.runtime.*
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimator
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.fees.FeeRatesByPriority
import build.wallet.bitcoin.metadata.FrozenOutPointsReader
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.InsufficientFundsForSendError
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logWarn
import build.wallet.statemachine.core.ErrorData
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.send.SendAppSegment
import build.wallet.statemachine.send.choosecoins.SendCoinSelectionUiState.*
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorContext
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiError
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiProps
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiStateMachine
import build.wallet.statemachine.transactions.fee.toUiError
import com.github.michaelbull.result.get
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.toImmutableMap

@BitkeyInject(ActivityScope::class)
class SendCoinSelectionUiStateMachineImpl(
  private val chooseCoinsUiStateMachine: ChooseCoinsUiStateMachine,
  private val bitcoinFeeRateEstimator: BitcoinFeeRateEstimator,
  private val bitcoinTransactionFeeEstimator: BitcoinTransactionFeeEstimator,
  private val bitcoinWalletService: BitcoinWalletService,
  private val feeEstimationErrorUiStateMachine: FeeEstimationErrorUiStateMachine,
  private val frozenOutPointsReader: FrozenOutPointsReader,
) : SendCoinSelectionUiStateMachine {
  @Composable
  override fun model(props: SendCoinSelectionUiProps): ScreenModel {
    var uiState: SendCoinSelectionUiState by remember { mutableStateOf(LoadingFeeRate) }
    // The coins locked when the choose-coins screen opened, or null if they couldn't be read. The
    // send was built without them, so a coin unlocked since then may need to be in it.
    var lockedAtOpen: Set<BdkOutPoint>? by remember { mutableStateOf(null) }

    return when (val state = uiState) {
      LoadingFeeRate -> {
        LaunchedEffect("load-fee-rate") {
          val feeRate = bitcoinFeeRateEstimator
            .getEstimatedFeeRates(props.account.config.bitcoinNetworkType)
            .onFailure { logWarn(throwable = it) { "Couldn't load fee rates to choose coins" } }
            .get()
            ?.forPriority(props.selectedPriority)
          lockedAtOpen = frozenOutPointsReader.frozenOutPoints().get()
          uiState = ChoosingCoins(
            feeRate = feeRate,
            selection = props.selectedOutPoints.ifEmpty { props.currentInputs }
          )
        }
        LoadingBodyModel(
          id = ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_LOADING,
          onBack = props.onBack
        ).asModalFullScreen()
      }

      is ChoosingCoins -> chooseCoinsUiStateMachine.model(
        ChooseCoinsUiProps(
          sendAmount = props.sendAmount,
          feeRate = state.feeRate,
          currentSelection = state.selection,
          insufficientSelection = state.insufficientSelection,
          onBack = {
            if (state.allChosenLocked) {
              // There's no selection left to go back to, so the customer leaves the coin step.
              props.onExit()
            } else {
              uiState = CheckingLocks(feeRate = state.feeRate)
            }
          },
          onCoinsChosen = { chosen ->
            // Done on the coins automatic selection already spends changes nothing.
            val unchanged = chosen == props.selectedOutPoints ||
              (props.selectedOutPoints.isEmpty() && chosen == props.currentInputs)
            if (unchanged) {
              uiState = CheckingLocks(feeRate = state.feeRate)
            } else {
              uiState = Rebuilding(
                feeRate = state.feeRate,
                selectedOutPoints = chosen,
                allChosenLocked = state.allChosenLocked
              )
            }
          },
          onUseAutomatic = {
            if (props.selectedOutPoints.isEmpty()) {
              uiState = CheckingLocks(feeRate = state.feeRate)
            } else {
              uiState = Rebuilding(
                feeRate = state.feeRate,
                selectedOutPoints = emptySet(),
                allChosenLocked = state.allChosenLocked
              )
            }
          }
        )
      )

      is CheckingLocks -> {
        LaunchedEffect("check-locks", state) {
          val frozen = frozenOutPointsReader.frozenOutPoints().get()
          val locked = frozen?.let { lockedCoinsSpent(props, frozen = it) }
          val remaining = props.selectedOutPoints - locked.orEmpty()
          // Automatic selection can spend a coin unlocked from its details, and a send-all has to.
          // The summary and any pre-built PSBTs left it out, so they're rebuilt to include it.
          val automaticCoinUnlocked = props.selectedOutPoints.isEmpty() && frozen != null &&
            lockedAtOpen.let { it == null || (it - frozen).isNotEmpty() }
          when {
            locked?.isEmpty() == true && !automaticCoinUnlocked -> props.onBack()
            // Every chosen coin was locked. No coins means automatic selection, so the customer
            // chooses again, or picks Auto select, rather than the send switching to automatic.
            props.selectedOutPoints.isNotEmpty() && remaining.isEmpty() ->
              uiState = ChoosingCoins(
                feeRate = state.feeRate,
                selection = emptySet(),
                allChosenLocked = true
              )
            else -> uiState = Rebuilding(feeRate = state.feeRate, selectedOutPoints = remaining)
          }
        }
        // No Back: leaving now would skip the check. It's a quick local read.
        LoadingBodyModel(
          title = "Updating transaction...",
          id = ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION,
          eventTrackerShouldTrack = false
        ).asModalFullScreen()
      }

      is Rebuilding -> {
        RebuildEffect(
          props = props,
          state = state,
          onInsufficient = {
            uiState = ChoosingCoins(
              feeRate = state.feeRate,
              selection = state.selectedOutPoints,
              insufficientSelection = state.selectedOutPoints,
              allChosenLocked = state.allChosenLocked
            )
          },
          onFailed = { error, cause ->
            uiState = RebuildFailed(
              feeRate = state.feeRate,
              selectedOutPoints = state.selectedOutPoints,
              error = error,
              cause = cause,
              allChosenLocked = state.allChosenLocked
            )
          }
        )
        LoadingBodyModel(
          title = "Updating transaction...",
          // Leaving this state cancels the rebuild.
          onBack = {
            uiState = ChoosingCoins(
              feeRate = state.feeRate,
              selection = state.selectedOutPoints.ifEmpty { props.currentInputs },
              allChosenLocked = state.allChosenLocked
            )
          },
          id = ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION,
          eventTrackerShouldTrack = false
        ).asModalFullScreen()
      }

      is RebuildFailed -> feeEstimationErrorUiStateMachine.model(
        FeeEstimationErrorUiProps(
          error = state.error,
          onBack = {
            uiState = ChoosingCoins(
              feeRate = state.feeRate,
              selection = state.selectedOutPoints.ifEmpty { props.currentInputs },
              allChosenLocked = state.allChosenLocked
            )
          },
          errorData = ErrorData(
            segment = SendAppSegment,
            actionDescription = "Updating a transfer for the chosen coins",
            cause = state.cause
          ),
          context = FeeEstimationErrorContext.Send
        )
      ).asModalFullScreen()
    }
  }

  /**
   * Returns the coins the send spends, chosen, picked automatically or in any pre-built PSBT, that
   * are in [frozen], such as one locked from its details on the choose-coins screen. When locks
   * can't be read, the caller rebuilds instead, and the build's own lock check decides.
   */
  private fun lockedCoinsSpent(
    props: SendCoinSelectionUiProps,
    frozen: Set<BdkOutPoint>,
  ): Set<BdkOutPoint> =
    (props.selectedOutPoints + props.currentInputs + props.preBuiltInputs)
      .filterTo(mutableSetOf()) { outPoint ->
        BdkOutPoint(txid = outPoint.txid.lowercase(), vout = outPoint.vout) in frozen
      }

  /**
   * Rebuilds the fees, and the PSBTs in the pre-built PSBT flow, for the selection in [state].
   * Calls [onInsufficient] when the chosen coins can't fund the selected arrival time.
   */
  @Composable
  private fun RebuildEffect(
    props: SendCoinSelectionUiProps,
    state: Rebuilding,
    onInsufficient: () -> Unit,
    onFailed: (FeeEstimationErrorUiError, Throwable) -> Unit,
  ) {
    val currentOnInsufficient by rememberUpdatedState(onInsufficient)
    val currentOnFailed by rememberUpdatedState(onFailed)
    LaunchedEffect("rebuild-for-selection", state) {
      val selectedOutPoints = state.selectedOutPoints
      val isManual = selectedOutPoints.isNotEmpty()
      if (props.usePreBuiltPsbts) {
        bitcoinWalletService.createPsbtsForSendAmount(
          sendAmount = props.sendAmount,
          recipientAddress = props.recipientAddress,
          selectedOutPoints = selectedOutPoints
        ).onSuccess { psbts ->
          when {
            psbts[props.selectedPriority] != null ->
              props.onSelectionChanged(selectedOutPoints, psbts.feesByPriority(), psbts)
            isManual -> currentOnInsufficient()
            else -> currentOnFailed(FeeEstimationErrorUiError.InsufficientFunds, NoPsbtForPriority)
          }
        }.onFailure { error ->
          when {
            error is InsufficientFundsForSendError && isManual -> currentOnInsufficient()
            error is InsufficientFundsForSendError ->
              currentOnFailed(FeeEstimationErrorUiError.InsufficientFunds, error)
            else -> currentOnFailed(FeeEstimationErrorUiError.Generic, error)
          }
        }
      } else {
        bitcoinTransactionFeeEstimator.getFeesForTransaction(
          priorities = EstimatedTransactionPriority.entries,
          account = props.account,
          recipientAddress = props.recipientAddress,
          amount = props.sendAmount,
          selectedOutPoints = selectedOutPoints
        ).onSuccess { fees ->
          when {
            props.selectedPriority in fees ->
              props.onSelectionChanged(selectedOutPoints, fees.toImmutableMap(), null)
            isManual -> currentOnInsufficient()
            else -> currentOnFailed(FeeEstimationErrorUiError.InsufficientFunds, NoPsbtForPriority)
          }
        }.onFailure { error ->
          when {
            error is FeeEstimationError.InsufficientFundsError && isManual -> currentOnInsufficient()
            else -> currentOnFailed(error.toUiError(), error)
          }
        }
      }
    }
  }
}

/** The send could be built, but not at the arrival time the customer picked. */
private object NoPsbtForPriority : Error("No transaction for the selected arrival time")

internal fun FeeRatesByPriority.forPriority(priority: EstimatedTransactionPriority): FeeRate =
  when (priority) {
    EstimatedTransactionPriority.FASTEST -> fastestFeeRate
    EstimatedTransactionPriority.THIRTY_MINUTES -> halfHourFeeRate
    EstimatedTransactionPriority.SIXTY_MINUTES -> hourFeeRate
  }

private fun PsbtsForSendAmount.feesByPriority(): ImmutableMap<EstimatedTransactionPriority, Fee> =
  EstimatedTransactionPriority.entries
    .mapNotNull { priority -> this[priority]?.let { priority to it.fee } }
    .toMap()
    .toImmutableMap()

private sealed interface SendCoinSelectionUiState {
  /** Loading the fee rate for the selected arrival time, which the choose-coins screen needs. */
  data object LoadingFeeRate : SendCoinSelectionUiState

  /**
   * The customer is choosing coins.
   *
   * @property feeRate the selected arrival time's fee rate, or `null` if it couldn't be loaded.
   * @property selection the coins selected when the screen opens.
   * @property insufficientSelection coins the customer chose that turned out not to fund the
   * selected arrival time, or empty.
   * @property allChosenLocked whether every coin the customer had chosen was locked. Back then
   * leaves the coin step, since there's no selection to go back to.
   */
  data class ChoosingCoins(
    val feeRate: FeeRate?,
    val selection: Set<BdkOutPoint>,
    val insufficientSelection: Set<BdkOutPoint> = emptySet(),
    val allChosenLocked: Boolean = false,
  ) : SendCoinSelectionUiState

  /**
   * The customer left the choose-coins screen without changing the selection. Checks whether a
   * coin the send spends was locked meanwhile, in which case the send is rebuilt without it. Under
   * automatic selection, a coin unlocked meanwhile also rebuilds the send, which can then spend it.
   */
  data class CheckingLocks(
    val feeRate: FeeRate?,
  ) : SendCoinSelectionUiState

  /**
   * Rebuilding the send for [selectedOutPoints], or for automatic selection when it's empty.
   * [allChosenLocked] carries [ChoosingCoins.allChosenLocked] back to the choose-coins screen.
   */
  data class Rebuilding(
    val feeRate: FeeRate?,
    val selectedOutPoints: Set<BdkOutPoint>,
    val allChosenLocked: Boolean = false,
  ) : SendCoinSelectionUiState

  /**
   * Rebuilding failed for a reason other than the chosen coins not covering the send.
   * [allChosenLocked] carries [ChoosingCoins.allChosenLocked] back to the choose-coins screen.
   */
  data class RebuildFailed(
    val feeRate: FeeRate?,
    val selectedOutPoints: Set<BdkOutPoint>,
    val error: FeeEstimationErrorUiError,
    val cause: Throwable,
    val allChosenLocked: Boolean = false,
  ) : SendCoinSelectionUiState
}
