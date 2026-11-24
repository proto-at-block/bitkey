package build.wallet.statemachine.coincontrol.detail

import androidx.compose.runtime.*
import bitkey.account.AccountConfigService
import build.wallet.bitcoin.address.OutputAddressDecoder
import build.wallet.bitcoin.blockchain.BitcoinBlockchain
import build.wallet.bitcoin.metadata.CoinControlGate
import build.wallet.bitcoin.metadata.UtxoLabel
import build.wallet.bitcoin.metadata.UtxoLabelId
import build.wallet.bitcoin.metadata.UtxoMetadataService
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Incoming
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Outgoing
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.UtxoConsolidation
import build.wallet.bitcoin.utxo.WalletUtxo
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.CoinSlideToLock
import build.wallet.feature.flags.CoinSlideToLockFeatureFlag
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.money.exchange.CurrencyConverter
import build.wallet.money.exchange.ExchangeRateService
import build.wallet.money.formatter.MoneyDisplayFormatter
import build.wallet.statemachine.coincontrol.toCoinRowModel
import build.wallet.statemachine.coincontrol.detail.CoinDetailEventTrackerScreenId.COIN_DETAIL_LOADING
import build.wallet.statemachine.coincontrol.detail.CoinDetailEventTrackerScreenId.COIN_DETAIL_LOAD_ERROR
import build.wallet.statemachine.coincontrol.detail.CoinDetailEventTrackerScreenId.COIN_DETAIL_UPDATE_ERROR
import build.wallet.statemachine.core.ButtonDataModel
import build.wallet.statemachine.core.ErrorData
import build.wallet.statemachine.core.ErrorFormBodyModel
import build.wallet.statemachine.core.ErrorFormBottomSheetModel
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.SheetModel
import build.wallet.statemachine.root.ChainTipRefreshInterval
import build.wallet.statemachine.send.SendAppSegment
import build.wallet.time.DateTimeFormatter
import build.wallet.time.TimeZoneProvider
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.mapBoth
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

@BitkeyInject(ActivityScope::class)
class CoinDetailUiStateMachineImpl(
  private val utxoMetadataService: UtxoMetadataService,
  private val coinControlGate: CoinControlGate,
  private val moneyDisplayFormatter: MoneyDisplayFormatter,
  private val dateTimeFormatter: DateTimeFormatter,
  private val timeZoneProvider: TimeZoneProvider,
  private val bitcoinBlockchain: BitcoinBlockchain,
  private val chainTipRefreshInterval: ChainTipRefreshInterval,
  private val accountConfigService: AccountConfigService,
  private val outputAddressDecoder: OutputAddressDecoder,
  private val exchangeRateService: ExchangeRateService,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val currencyConverter: CurrencyConverter,
  private val coinSlideToLockFeatureFlag: CoinSlideToLockFeatureFlag,
) : CoinDetailUiStateMachine {
  @Composable
  override fun model(props: CoinDetailUiProps): ScreenModel {
    // Kept above the loading and error branches, so a save outlives the coin briefly reloading
    // or failing to load.
    val scope = rememberStableCoroutineScope()
    val state = remember { CoinDetailState(scope) }
    val canLeave = state.canLeave()
    LaunchedEffect(canLeave) {
      // Checks the state again as it is now, since a save can start, or fail and finish, before
      // the effect runs. It also needs this composition to have seen it, so an effect from an
      // earlier composition that runs late doesn't leave a second time.
      if (canLeave && state.canLeave()) props.onBack()
    }
    // A save that fails while the coin is loading or can't load shows its error there too.
    val updateFailedSheet = (state.overlay as? Overlay.UpdateFailed)?.let { failed ->
      updateFailedSheetModel(
        failure = failed.failure,
        error = failed.error,
        onGotIt = { state.dismissError(failed) },
        onClosed = { state.closeError(failed) }
      )
    }

    // `null` until known, which doesn't leave the screen.
    val coinControlOn by remember { coinControlGate.isOn() }.collectAsState(initial = null)
    if (coinControlOn == false) {
      // Callers gate entry on coin control being on; this keeps the screen unreachable if one
      // doesn't.
      LaunchedEffect("coin-control-disabled") { state.forceLeave() }
      // A save still running when coin control turns off shows its error here if it fails.
      return LoadingBodyModel(id = COIN_DETAIL_LOADING, onBack = state::leave)
        .asRootScreen(bottomSheetModel = updateFailedSheet)
    }

    val walletUtxosResult by remember { utxoMetadataService.walletUtxos() }
      .collectAsState(initial = Ok<WalletUtxos?>(null))

    return walletUtxosResult.mapBoth(
      success = { walletUtxos ->
        val coin = walletUtxos?.all?.firstOrNull { it.outPoint == props.outPoint }
        when {
          walletUtxos == null ->
            LoadingBodyModel(id = COIN_DETAIL_LOADING, onBack = state::leave)
              .asRootScreen(bottomSheetModel = updateFailedSheet)
          coin == null -> {
            // The coin was spent while the screen was open, or it isn't one of the wallet's.
            LaunchedEffect("coin-not-found") { state.forceLeave() }
            LoadingBodyModel(id = COIN_DETAIL_LOADING, onBack = state::leave)
              .asRootScreen(bottomSheetModel = updateFailedSheet)
          }
          else -> coinDetailModel(props, coin, state)
        }
      },
      failure = { error -> loadErrorModel(state, error, updateFailedSheet) }
    )
  }

  @Composable
  private fun coinDetailModel(
    props: CoinDetailUiProps,
    coin: WalletUtxo,
    state: CoinDetailState,
  ): ScreenModel {
    var chainTipHeight by remember { mutableStateOf<Long?>(null) }
    val slideToLockFlag by remember { coinSlideToLockFeatureFlag.flagValue() }.collectAsState()
    val labelsResult by remember { utxoMetadataService.labels() }
      .collectAsState(initial = null)

    // Confirmations go up with each block, so the tip is read again while the screen is open. A
    // failed read keeps the last tip that was read.
    LaunchedEffect("chain-tip") {
      while (true) {
        bitcoinBlockchain.getLatestBlockHeight().get()?.let { chainTipHeight = it }
        delay(chainTipRefreshInterval.value)
      }
    }

    val timeZone = remember { timeZoneProvider.current() }
    val network = remember { accountConfigService.activeOrDefaultConfig() }
      .collectAsState().value.bitcoinNetworkType
    val address = remember(coin.utxo.txOut.scriptPubkey, network) {
      outputAddressDecoder.decode(coin.utxo.txOut.scriptPubkey, network)
    }
    val exchangeRates by remember { exchangeRateService.exchangeRates }.collectAsState()
    val fiatCurrency by remember { fiatCurrencyPreferenceRepository.fiatCurrencyPreference }
      .collectAsState()
    // Shares the coin list's formatting, so the amounts, date and labels read the same here.
    val row = coin.toCoinRowModel(
      address = address,
      fiatAmount = currencyConverter.convert(coin.amount, fiatCurrency, exchangeRates),
      moneyDisplayFormatter = moneyDisplayFormatter,
      dateTimeFormatter = dateTimeFormatter,
      timeZone = timeZone
    )

    fun saveLocked(isLocked: Boolean) {
      // One lock change at a time, so only its own save releases the switch.
      if (state.pendingLocked != null) return
      state.pendingLocked = isLocked
      state.savedLocked = null
      state.save(
        edit = { utxoMetadataService.setFrozen(setOf(props.outPoint), isFrozen = isLocked) },
        // The coin list can show the saved value a moment after the save finishes, so the slider
        // keeps it until then rather than flicking back.
        onSaved = {
          state.pendingLocked = null
          state.savedLocked = isLocked
          state.isSavedLockShown = false
        },
        onFailed = { error ->
          state.pendingLocked = null
          // The label sheet can open while the lock saves. It comes back, with its choice, once
          // the error is dismissed.
          state.showFailure(if (isLocked) UpdateFailure.Lock else UpdateFailure.Unlock, error)
        }
      )
    }

    val pendingLocked = state.pendingLocked
    FollowCoinOnceSaved(state = state, coinIsFrozen = coin.isFrozen)
    val body = CoinDetailBodyModel(
      onBack = state::leave,
      titleText = coin.titleText(),
      address = address?.address,
      outputText = row.titleText,
      receivedText = row.detailText,
      confirmationsText = coin.confirmations(chainTipHeight)?.let(::confirmationsText),
      amountText = row.amountText,
      secondaryAmountText = row.secondaryAmountText,
      createdByText = coin.outPoint.txid.value.let { "${it.take(4)}...${it.takeLast(4)}" },
      labelNames = row.labelNames,
      isLocked = state.shownLocked(coinIsFrozen = coin.isFrozen),
      isLockUpdating = pendingLocked != null,
      isConfirmingUnlock = state.overlay == Overlay.ConfirmingUnlock,
      isLeaving = state.isLeaving,
      slideToLock = CoinSlideToLock.from(slideToLockFlag.value),
      onLockedChange = { isLocked ->
        when {
          state.pendingLocked != null -> Unit
          isLocked -> saveLocked(isLocked = true)
          // Unlocking lets the coin be spent again, including by automatic coin selection, so
          // the customer confirms it first.
          else -> state.overlay = Overlay.ConfirmingUnlock
        }
      },
      onEditLabels = {
        // A sheet closed while its labels save reopens with the labels being saved, and one an
        // error covered reopens with its choice.
        state.overlay = Overlay.EditingLabels(
          selectedLabelIds = state.savingLabelIds
            ?: state.takeSetAsideLabels()?.selectedLabelIds
            ?: coin.labels.map { it.id }.toSet()
        )
      }
    )

    return body.asRootScreen(
      bottomSheetModel = when (val current = state.overlay) {
        is Overlay.EditingLabels -> labelsResult?.let { result ->
          labelsSheetModel(
            labelsResult = result,
            editing = current,
            isSaving = state.savingLabelIds != null,
            coinTitleText = body.titleText,
            coinAmountText = body.amountText,
            coinSecondaryAmountText = body.secondaryAmountText,
            onManageLabels = props.onManageLabels,
            onToggle = state::toggleLabel,
            onSave = { existingLabelIds -> saveLabels(props, state, existingLabelIds) },
            // Stays open while its labels save, so a newer choice can't be lost to that save's
            // result.
            onBack = {
              if (state.savingLabelIds == null) state.overlay = null
            },
            // The sheet is already gone by the time it reports closing, even while its labels
            // save. That save keeps going and shows an error if it fails. Whatever replaced the
            // sheet in the meantime, like an error, stays.
            onClosed = {
              if (state.overlay is Overlay.EditingLabels) state.overlay = null
            }
          )
        }
        is Overlay.UpdateFailed -> updateFailedSheetModel(
          failure = current.failure,
          error = current.error,
          onGotIt = { state.dismissError(current) },
          onClosed = { state.closeError(current) }
        )
        Overlay.ConfirmingUnlock -> SheetModel(
          // A sheet reports closing once it's hidden, so it only clears itself, not an error that
          // replaced it in the meantime.
          onClosed = { if (state.overlay == Overlay.ConfirmingUnlock) state.overlay = null },
          body = CoinUnlockSheetBodyModel(
            onBack = { if (state.overlay == Overlay.ConfirmingUnlock) state.overlay = null },
            onUnlock = {
              state.overlay = null
              saveLocked(isLocked = false)
            }
          )
        )
        null -> null
      }
    )
  }

  /**
   * Lets the switch follow the coin again after a lock saves. Until the coin list shows the saved
   * value, the switch keeps it. Once the list has shown it, the next change in the list is the
   * coin's, like a sync, and the switch follows it. If the list doesn't show it soon, a sync
   * changed it again first, and the switch follows that.
   */
  @Composable
  private fun FollowCoinOnceSaved(
    state: CoinDetailState,
    coinIsFrozen: Boolean,
  ) {
    val savedLocked = state.savedLocked
    LaunchedEffect(savedLocked, coinIsFrozen) {
      when {
        savedLocked == null -> Unit
        coinIsFrozen == savedLocked -> state.isSavedLockShown = true
        state.isSavedLockShown -> state.savedLocked = null
        else -> {
          delay(SAVED_LOCK_GRACE)
          state.savedLocked = null
        }
      }
    }
  }

  /**
   * Saves the label sheet's latest choice, so a tap that lands before the sheet updates counts.
   * A label deleted while the sheet was open can't be assigned.
   */
  private fun saveLabels(
    props: CoinDetailUiProps,
    state: CoinDetailState,
    existingLabelIds: Set<UtxoLabelId>,
  ) {
    if (state.savingLabelIds != null) return
    val latest = state.overlay as? Overlay.EditingLabels ?: return
    val labelIds = latest.selectedLabelIds intersect existingLabelIds
    state.savingLabelIds = labelIds
    state.save(
      edit = { utxoMetadataService.setLabels(props.outPoint, labelIds) },
      onSaved = {
        state.savingLabelIds = null
        // The sheet shows the labels that saved, so it closes, including one an error covers.
        when (val overlay = state.overlay) {
          is Overlay.EditingLabels -> state.overlay = null
          is Overlay.UpdateFailed -> state.overlay = overlay.copy(labelsDraft = null)
          else -> Unit
        }
      },
      onFailed = { error ->
        state.savingLabelIds = null
        // An open sheet comes back with its choice, so the customer can try again.
        state.showFailure(UpdateFailure.Labels, error)
      }
    )
  }

  private fun labelsSheetModel(
    labelsResult: Result<List<UtxoLabel>, UtxoMetadataServiceError>,
    editing: Overlay.EditingLabels,
    isSaving: Boolean,
    coinTitleText: String,
    coinAmountText: String,
    coinSecondaryAmountText: String?,
    onManageLabels: (() -> Unit)?,
    onToggle: (UtxoLabelId) -> Unit,
    onSave: (existingLabelIds: Set<UtxoLabelId>) -> Unit,
    onBack: () -> Unit,
    onClosed: () -> Unit,
  ): SheetModel =
    labelsResult.mapBoth(
      success = { labels ->
        SheetModel(
          onClosed = onClosed,
          body = CoinLabelsSheetBodyModel(
            onBack = onBack,
            coinTitleText = coinTitleText,
            coinAmountText = coinAmountText,
            coinSecondaryAmountText = coinSecondaryAmountText,
            labels = labels.map { label ->
              CoinLabelOptionModel(
                id = label.id.value,
                name = label.name,
                isSelected = label.id in editing.selectedLabelIds,
                onToggle = { onToggle(label.id) }
              )
            }.toImmutableList(),
            isSaving = isSaving,
            onDone = { onSave(labels.map { it.id }.toSet()) },
            onManageLabels = onManageLabels
          )
        )
      },
      failure = { error ->
        updateFailedSheetModel(
          failure = UpdateFailure.LoadLabels,
          error = error,
          onGotIt = onClosed,
          onClosed = onClosed
        )
      }
    )

  private fun updateFailedSheetModel(
    failure: UpdateFailure,
    error: UtxoMetadataServiceError,
    onGotIt: () -> Unit,
    onClosed: () -> Unit,
  ): SheetModel =
    ErrorFormBottomSheetModel(
      title = when (failure) {
        UpdateFailure.Lock -> "We couldn't lock this coin"
        UpdateFailure.Unlock -> "We couldn't unlock this coin"
        UpdateFailure.Labels -> "We couldn't save this coin's labels"
        UpdateFailure.Changes -> "We couldn't save your changes to this coin"
        UpdateFailure.LoadLabels -> "We couldn't load your labels"
      },
      subline = "Please try again.",
      primaryButton = ButtonDataModel(text = "Got it", onClick = onGotIt),
      eventTrackerScreenId = COIN_DETAIL_UPDATE_ERROR,
      errorData = ErrorData(
        segment = SendAppSegment,
        actionDescription = when (failure) {
          UpdateFailure.Lock -> "Locking a coin"
          UpdateFailure.Unlock -> "Unlocking a coin"
          UpdateFailure.Labels -> "Saving a coin's labels"
          UpdateFailure.Changes -> "Saving changes to a coin"
          UpdateFailure.LoadLabels -> "Loading labels for a coin"
        },
        cause = error
      ),
      onClosed = onClosed
    )

  private fun loadErrorModel(
    state: CoinDetailState,
    error: UtxoMetadataServiceError,
    updateFailedSheet: SheetModel?,
  ): ScreenModel =
    ErrorFormBodyModel(
      title = "We couldn't load this coin",
      subline = "Go back and try again.",
      primaryButton = ButtonDataModel(text = "Go Back", onClick = state::leave),
      eventTrackerScreenId = COIN_DETAIL_LOAD_ERROR,
      errorData = ErrorData(
        segment = SendAppSegment,
        actionDescription = "Loading a coin's details",
        cause = error
      )
    ).asRootScreen(bottomSheetModel = updateFailedSheet)

  /**
   * How many confirmations the coin has at [chainTipHeight]: none while it's unconfirmed, or
   * `null` when it's confirmed but the tip isn't known yet. Legacy BDK wallets don't report a
   * coin's confirmation height, so it falls back to the source transaction's block.
   */
  private fun WalletUtxo.confirmations(chainTipHeight: Long?): Long? {
    val height = utxo.confirmationHeight
      ?: (sourceTransaction?.confirmationStatus as? Confirmed)?.blockTime?.height
      ?: return 0
    if (chainTipHeight == null) return null
    // The tip can briefly trail the wallet's sync, but a confirmed coin has at least one.
    return maxOf(chainTipHeight - height + 1, 1)
  }

  private fun confirmationsText(confirmations: Long): String? =
    when (confirmations) {
      // An unconfirmed coin already reads "Pending".
      0L -> null
      1L -> "1 confirmation"
      else -> "$confirmations confirmations"
    }

  /**
   * What the coin is, from the transaction that created it: a coin from a send is its change, and
   * one from a consolidation is the consolidated coin.
   */
  private fun WalletUtxo.titleText(): String =
    when (sourceTransaction?.transactionType) {
      Outgoing -> "Change"
      UtxoConsolidation -> "Consolidated"
      Incoming, null -> "Received"
    }

  /**
   * What the screen keeps while it moves between loading, a load error and the coin: the open
   * sheet, the lock being saved, and the saves still running.
   *
   * Saves run in the screen's scope, which ends when the screen does. Leaving waits until every
   * save is done, so a lock or labels the screen already shows aren't lost. A save that fails
   * cancels leaving, so the customer sees the error.
   */
  @Stable
  private class CoinDetailState(private val scope: CoroutineScope) {
    var overlay by mutableStateOf<Overlay?>(null)

    /**
     * The lock value being saved, shown on the switch until its save finishes, or `null` when no
     * change is saving. Only that save clears it, so the switch can't be changed while it runs,
     * even once the coin list shows the new value.
     */
    var pendingLocked by mutableStateOf<Boolean?>(null)

    /**
     * The lock value that just saved, shown on the switch until the coin list shows it too, or
     * `null` once it does or there's no such value.
     */
    var savedLocked by mutableStateOf<Boolean?>(null)

    /**
     * Whether the coin list has shown [savedLocked]. It isn't state, since learning it changes
     * nothing on the screen.
     */
    var isSavedLockShown = false

    /** The lock value the switch shows, for a coin whose list value is [coinIsFrozen]. */
    fun shownLocked(coinIsFrozen: Boolean): Boolean = pendingLocked ?: savedLocked ?: coinIsFrozen

    /**
     * The labels being saved, or `null` when none are. While they save, the label sheet shows
     * them and can't be changed, and it reopens with them if it was closed.
     */
    var savingLabelIds by mutableStateOf<Set<UtxoLabelId>?>(null)
    var savesInProgress by mutableIntStateOf(0)
      private set
    /** Whether the customer chose to leave. A failed save cancels it. */
    var isLeaving by mutableStateOf(false)
      private set

    /**
     * Whether the screen has to close, because the coin is gone or coin control is off. A failed
     * save doesn't cancel it; the screen closes once its error is dismissed.
     */
    var mustLeave by mutableStateOf(false)
      private set

    fun leave() {
      isLeaving = true
    }

    /**
     * Whether the screen can close now: no save is running, and the customer chose to leave, or
     * the screen has to and no failed save's error is waiting to be dismissed.
     */
    fun canLeave(): Boolean =
      savesInProgress == 0 && (isLeaving || (mustLeave && overlay !is Overlay.UpdateFailed))

    /** The label sheet, if it's open or covered by an error. */
    fun openLabels(): Overlay.EditingLabels? =
      when (val current = overlay) {
        is Overlay.EditingLabels -> current
        is Overlay.UpdateFailed -> current.labelsDraft
        else -> null
      }

    /**
     * Toggles a label in the open label sheet's latest choice, so two taps before the sheet updates
     * both count. Labels can't change while they save.
     */
    fun toggleLabel(labelId: UtxoLabelId) {
      if (savingLabelIds != null) return
      val latest = overlay as? Overlay.EditingLabels ?: return
      overlay = latest.copy(
        selectedLabelIds = when (labelId) {
          in latest.selectedLabelIds -> latest.selectedLabelIds - labelId
          else -> latest.selectedLabelIds + labelId
        }
      )
    }

    /**
     * Shows a failed save's error over the label sheet, if it's open, which comes back once the
     * error is dismissed. A lock and labels can save at once, so when an error is already showing,
     * it becomes one error for both.
     */
    fun showFailure(failure: UpdateFailure, error: UtxoMetadataServiceError) {
      overlay = Overlay.UpdateFailed(
        failure = if (overlay is Overlay.UpdateFailed) UpdateFailure.Changes else failure,
        error = error,
        labelsDraft = openLabels()
      )
    }

    /** A label sheet an error covered, kept for Manage once the error was swiped away. */
    private var setAsideLabels: Overlay.EditingLabels? = null

    /**
     * Closes [failed] with "Got it", and shows the label sheet it covered, if any. A newer error
     * that replaced it stays.
     */
    fun dismissError(failed: Overlay.UpdateFailed) {
      if (overlay === failed) overlay = failed.labelsDraft
    }

    /**
     * The error was swiped away. The sheet is already hidden, and showing the label sheet in its
     * place would leave that hidden too, so the sheet's choice is kept for Manage instead.
     */
    fun closeError(failed: Overlay.UpdateFailed) {
      // A sheet reports closing once it's hidden, so only that error is cleared, not a newer one
      // that replaced it in the meantime.
      if (overlay !== failed) return
      // An error with no label sheet behind it keeps a choice set aside earlier.
      failed.labelsDraft?.let { setAsideLabels = it }
      overlay = null
    }

    fun takeSetAsideLabels(): Overlay.EditingLabels? =
      setAsideLabels.also { setAsideLabels = null }

    fun forceLeave() {
      mustLeave = true
    }

    fun save(
      edit: suspend () -> Result<Unit, UtxoMetadataServiceError>,
      onSaved: () -> Unit,
      onFailed: (UtxoMetadataServiceError) -> Unit,
    ) {
      savesInProgress++
      scope.launch {
        try {
          edit()
            .onSuccess { onSaved() }
            .onFailure { error ->
              isLeaving = false
              onFailed(error)
            }
        } finally {
          savesInProgress--
        }
      }
    }
  }

  private sealed interface Overlay {
    /** The customer is choosing the coin's labels in the label sheet. */
    data class EditingLabels(
      val selectedLabelIds: Set<UtxoLabelId>,
    ) : Overlay

    /** The customer is asked to confirm unlocking the coin. */
    data object ConfirmingUnlock : Overlay

    /**
     * A save failed.
     *
     * @property labelsDraft the label sheet the error covers, reopened once it's dismissed.
     */
    data class UpdateFailed(
      val failure: UpdateFailure,
      val error: UtxoMetadataServiceError,
      val labelsDraft: EditingLabels? = null,
    ) : Overlay
  }

  private enum class UpdateFailure {
    Lock,
    Unlock,
    Labels,

    /** A lock and the labels both failed to save. */
    Changes,
    LoadLabels,
  }
}

/** How long the switch keeps a saved lock value for the coin list to show it too. */
private val SAVED_LOCK_GRACE = 1.seconds
