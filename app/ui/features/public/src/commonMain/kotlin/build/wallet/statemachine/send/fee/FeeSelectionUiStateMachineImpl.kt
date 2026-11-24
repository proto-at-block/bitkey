package build.wallet.statemachine.send.fee

import androidx.compose.runtime.*
import build.wallet.account.AccountService
import build.wallet.analytics.events.screen.id.SendEventTrackerScreenId
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.fees.BitcoinTransactionBaseCalculator
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError.NoActiveAccountError
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.sendAllBaseAmount
import build.wallet.bitcoin.metadata.FrozenOutPointsReader
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.SIXTY_MINUTES
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.THIRTY_MINUTES
import build.wallet.bitcoin.transactions.TransactionPriorityPreference
import build.wallet.bitcoin.transactions.getTransactionData
import build.wallet.bitkey.account.FullAccount
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logError
import build.wallet.logging.logWarn
import build.wallet.money.BitcoinMoney
import build.wallet.statemachine.core.BodyModel
import build.wallet.statemachine.core.ErrorData
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.moneyhome.MoneyHomeAppSegment
import build.wallet.statemachine.send.fee.FeeOptionsUiState.*
import build.wallet.statemachine.transactions.fee.*
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Size.Footer
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import com.ionspin.kotlin.bignum.integer.toBigInteger
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.immutableMapOf
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

@BitkeyInject(ActivityScope::class)
class FeeSelectionUiStateMachineImpl(
  private val bitcoinTransactionFeeEstimator: BitcoinTransactionFeeEstimator,
  private val transactionPriorityPreference: TransactionPriorityPreference,
  private val feeOptionListUiStateMachine: FeeOptionListUiStateMachine,
  private val transactionBaseCalculator: BitcoinTransactionBaseCalculator,
  private val bitcoinWalletService: BitcoinWalletService,
  private val accountService: AccountService,
  private val feeEstimationErrorUiStateMachine: FeeEstimationErrorUiStateMachine,
  private val frozenOutPointsReader: FrozenOutPointsReader,
) : FeeSelectionUiStateMachine {
  @Composable
  override fun model(props: FeeSelectionUiProps): BodyModel {
    var uiState: FeeOptionsUiState by remember {
      mutableStateOf(
        if (props.preBuiltPsbts != null) {
          // Compute initial state synchronously from pre-built PSBTs
          val psbts = props.preBuiltPsbts
          val feesMap = mutableMapOf<EstimatedTransactionPriority, build.wallet.bitcoin.fees.Fee>()

          psbts.fastest?.let { feesMap[FASTEST] = it.fee }
          psbts.thirtyMinutes?.let { feesMap[THIRTY_MINUTES] = it.fee }
          feesMap[SIXTY_MINUTES] = psbts.sixtyMinutes.fee

          val fees = feesMap.toImmutableMap()

          val transactionBaseAmount = when (props.sendAmount) {
            is ExactAmount -> props.sendAmount.money
            is SendAll -> {
              // A send-all PSBT has no change, so it spends its amount plus its fee.
              val sixtyMinutes = psbts.sixtyMinutes
              val spendableAmount =
                BitcoinMoney.sats(sixtyMinutes.amountSats.toBigInteger()) + sixtyMinutes.fee.amount
              sendAllBaseAmount(spendableAmount, fees)
            }
          }

          // LaunchedEffect below will update it based on preference.
          val defaultPriority = fees.defaultPriority(preferredPriority = null)

          if (props.preselectedPriority != null) {
            ProceedingWithPreselectedFeeUiState(
              transactionBaseAmount = transactionBaseAmount,
              fees = fees,
              selectedPriority = props.preselectedPriority
            )
          } else {
            SelectingFeeUiState(transactionBaseAmount, fees, defaultPriority)
          }
        } else {
          LoadingTransactionInfoUiState
        }
      )
    }

    // Update the selected priority based on preference for pre-built PSBTs
    LaunchedEffect("priority-preference", props.preBuiltPsbts) {
      if (props.preBuiltPsbts != null && uiState is SelectingFeeUiState) {
        val selectingState = uiState as SelectingFeeUiState
        val fees = selectingState.fees

        val preferredPriority = fees.defaultPriority(transactionPriorityPreference.get())

        // Update state if the preferred priority is different from the default
        if (preferredPriority != selectingState.selectedPriority) {
          uiState = selectingState.copy(selectedPriority = preferredPriority)
        }
      }
    }

    var feeLoadAttempt by remember { mutableIntStateOf(0) }
    var loadedFrozenOutPoints by remember { mutableStateOf<Set<BdkOutPoint>?>(null) }
    ReloadSendAllFeesWhenLocksChangeEffect(
      props = props,
      currentUiState = { uiState },
      loadedFrozenOutPoints = { loadedFrozenOutPoints },
      onLocksChanged = {
        loadedFrozenOutPoints = null
        feeLoadAttempt++
        uiState = LoadingTransactionInfoUiState
      }
    )

    return uiState.let { state ->
      when (state) {
        LoadingTransactionInfoUiState ->
          LoadingTransactionInfoModel(
            props,
            loadAttempt = feeLoadAttempt,
            onFrozenOutPointsRead = { loadedFrozenOutPoints = it },
            onFeesLoadFailed = { error ->
              uiState =
                FeeEstimationErrorUiState(
                  error = error.toUiError(),
                  errorData = error.toErrorData(
                    segment = MoneyHomeAppSegment.Transactions,
                    actionDescription = "Estimating fees for a send transaction"
                  )
                )
            },
            onFeesLoaded = { transactionBaseAmount, fees, defaultPriority ->
              uiState = if (props.preselectedPriority != null) {
                ProceedingWithPreselectedFeeUiState(
                  transactionBaseAmount = transactionBaseAmount,
                  fees = fees,
                  selectedPriority = props.preselectedPriority
                )
              } else {
                SelectingFeeUiState(transactionBaseAmount, fees, defaultPriority)
              }
            }
          )

        is ProceedingWithPreselectedFeeUiState -> {
          // Directly proceed with the preselected fee
          SideEffect {
            props.onContinue(state.selectedPriority, state.fees)
          }

          LoadingBodyModel(
            title = "Processing...",
            onBack = props.onBack,
            id = null,
            eventTrackerShouldTrack = false
          )
        }

        is SelectingFeeUiState ->
          SelectingFeeModel(
            props = props,
            state = state,
            onFeeSelected = {
              uiState = state.copy(selectedPriority = it)
            }
          )

        is FeeEstimationErrorUiState ->
          feeEstimationErrorUiStateMachine.model(
            FeeEstimationErrorUiProps(
              error = state.error,
              onBack = props.onBack,
              errorData = state.errorData,
              context = FeeEstimationErrorContext.Send
            )
          )
      }
    }
  }

  /**
   * Send Max's base amount and fees depend on which coins are locked, and locks can change while
   * this screen is open, for example when another device's locks sync in. Calls [onLocksChanged]
   * when locks no longer match [loadedFrozenOutPoints], the ones fees were loaded with, so they
   * can be loaded again. A selection or pre-built PSBTs fix the coins up front, and a preselected
   * speed moves on without showing options, so those don't reload.
   */
  @Composable
  private fun ReloadSendAllFeesWhenLocksChangeEffect(
    props: FeeSelectionUiProps,
    currentUiState: () -> FeeOptionsUiState,
    loadedFrozenOutPoints: () -> Set<BdkOutPoint>?,
    onLocksChanged: () -> Unit,
  ) {
    val reloads = props.sendAmount is SendAll &&
      props.selectedOutPoints.isEmpty() &&
      props.preBuiltPsbts == null &&
      props.preselectedPriority == null
    if (!reloads) return

    val currentUiStateReader by rememberUpdatedState(currentUiState)
    val loadedFrozenOutPointsReader by rememberUpdatedState(loadedFrozenOutPoints)
    val currentOnLocksChanged by rememberUpdatedState(onLocksChanged)
    LaunchedEffect("reload-send-all-when-locks-change") {
      frozenOutPointsReader.frozenOutPointsUpdates()
        // Like the fee load, treat locks that can't be read as none.
        .map { it.getOrElse { emptySet() } }
        .collect { frozenOutPoints ->
          val state = currentUiStateReader()
          val showsFees = state is LoadingTransactionInfoUiState || state is SelectingFeeUiState
          val loadedWith = loadedFrozenOutPointsReader()
          if (showsFees && loadedWith != null && frozenOutPoints != loadedWith) {
            currentOnLocksChanged()
          }
        }
    }
  }

  @Composable
  private fun SelectingFeeModel(
    props: FeeSelectionUiProps,
    state: SelectingFeeUiState,
    onFeeSelected: (EstimatedTransactionPriority) -> Unit,
  ): BodyModel {
    val options = feeOptionListUiStateMachine.model(
      props = FeeOptionListProps(
        transactionBaseAmount = state.transactionBaseAmount,
        fees = state.fees,
        defaultPriority = state.selectedPriority,
        exchangeRates = props.exchangeRates,
        selectedOutPoints = props.selectedOutPoints,
        onOptionSelected = {
          onFeeSelected(it)
        }
      )
    )

    return FeeOptionsBodyModel(
      title = "Select a transfer speed",
      feeOptions = options,
      primaryButton =
        ButtonModel(
          text = "Continue",
          size = Footer,
          isEnabled = options.options.any { it.selected }, // enable if an option is selected
          onClick = StandardClick {
            props.onContinue(
              state.selectedPriority,
              state.fees
            )
          }
        ),
      onBack = props.onBack
    )
  }

  @Composable
  private fun LoadingTransactionInfoModel(
    props: FeeSelectionUiProps,
    loadAttempt: Int,
    onFrozenOutPointsRead: (Set<BdkOutPoint>) -> Unit,
    onFeesLoadFailed: (FeeEstimationError) -> Unit,
    onFeesLoaded: (
      BitcoinMoney,
      ImmutableMap<EstimatedTransactionPriority, Fee>,
      EstimatedTransactionPriority,
    ) -> Unit,
  ): BodyModel {
    LoadingTransactionInfoEffect(
      props,
      loadAttempt,
      onFrozenOutPointsRead,
      onFeesLoadFailed,
      onFeesLoaded
    )

    return LoadingBodyModel(
      title = "Loading fees...",
      onBack = props.onBack,
      id = SendEventTrackerScreenId.SEND_LOADING_FEE_OPTIONS,
      eventTrackerShouldTrack = false
    )
  }

  @Composable
  private fun LoadingTransactionInfoEffect(
    props: FeeSelectionUiProps,
    loadAttempt: Int,
    onFrozenOutPointsRead: (Set<BdkOutPoint>) -> Unit,
    onFeesLoadFailed: (FeeEstimationError) -> Unit,
    onFeesLoaded: (
      BitcoinMoney,
      ImmutableMap<EstimatedTransactionPriority, Fee>,
      EstimatedTransactionPriority,
    ) -> Unit,
  ) {
    val currentOnFeesLoadFailed by rememberUpdatedState(onFeesLoadFailed)
    val currentOnFeesLoaded by rememberUpdatedState(onFeesLoaded)
    val currentOnFrozenOutPointsRead by rememberUpdatedState(onFrozenOutPointsRead)
    LaunchedEffect("fetching-fee-options", loadAttempt) {
      // Without a selection, locked coins can't pay for the send, so they don't count. If locks
      // can't be read, this falls back to the whole balance, like the amount screen; the send
      // itself still fails closed.
      val frozenOutPoints = frozenOutPointsReader.frozenOutPoints().getOrElse { error ->
        logWarn(throwable = error) { "Couldn't read locked coins for fee selection" }
        emptySet()
      }
      currentOnFrozenOutPointsRead(frozenOutPoints)
      val spendableAmount = bitcoinWalletService.getTransactionData()
        .unlockedSpendableAmount(props.selectedOutPoints, frozenOutPoints)

      val account = accountService.activeAccount().first()
      if (account !is FullAccount) {
        logError {
          "No active full account found, when fetching fee options. Found account: $account."
        }
        currentOnFeesLoadFailed(NoActiveAccountError)
        return@LaunchedEffect
      }

      bitcoinTransactionFeeEstimator.getFeesForTransaction(
        priorities = props.preselectedPriority?.let { listOf(it) }
          ?: EstimatedTransactionPriority.entries,
        account = account,
        recipientAddress = props.recipientAddress,
        amount = props.sendAmount,
        selectedOutPoints = props.selectedOutPoints,
        preselectedInputs = props.automaticInputs
      )
        .onFailure { currentOnFeesLoadFailed(it) }
        .onSuccess {
          val fees = it.toImmutableMap()

          val minimumTransactionAmount =
            transactionBaseCalculator.minimumSatsRequiredForTransaction(
              spendableAmount = spendableAmount,
              sendAmount = props.sendAmount,
              fees = fees
            )

          when (props.sendAmount) {
            is ExactAmount -> {
              // If the base transaction amount required is greater than the balance, show insufficient
              // funds screen.
              if (minimumTransactionAmount > spendableAmount) {
                currentOnFeesLoadFailed(FeeEstimationError.InsufficientFundsError)
                return@LaunchedEffect
              }
            }
            is SendAll -> {
              // If the base transaction amount required is negative, the customer's available funds
              // will not be enough to cover the fees to create the Send All transaction.
              if (minimumTransactionAmount.isNegative) {
                currentOnFeesLoadFailed(FeeEstimationError.InsufficientFundsError)
                return@LaunchedEffect
              }
            }
          }

          // if we have a priority preference and there is a fee for it, we will mark it as selected
          // otherwise we will default to the 30 min option
          val selectedPriority = fees.defaultPriority(transactionPriorityPreference.get())

          if (fees.isEmpty()) {
            // when empty, we will continue with the default priority
            props.onContinue(selectedPriority, immutableMapOf())
          } else {
            // otherwise we will display the fees

            // Use `transactionBaseAmount` if we are sending all, since that is calculated using
            // the send amount minus the fastest possible feerate. Else, just take whatever gets
            // passed in here.
            val transactionAmount = when (props.sendAmount) {
              SendAll -> minimumTransactionAmount
              is ExactAmount -> props.sendAmount.money
            }
            currentOnFeesLoaded(transactionAmount, fees, selectedPriority)
          }
        }
    }
  }
}

private sealed interface FeeOptionsUiState {
  /**
   * The user is selecting the fee option they want to use.
   * @property transactionBaseAmount the amount, before fees, the user is trying to send.
   * @property defaultPriority the default priority we select when the user goes to the selection screen.
   * @property selectedPriority the priority the user has selected.
   */
  data class SelectingFeeUiState(
    val transactionBaseAmount: BitcoinMoney,
    val fees: ImmutableMap<EstimatedTransactionPriority, Fee>,
    val defaultPriority: EstimatedTransactionPriority,
    val selectedPriority: EstimatedTransactionPriority = defaultPriority,
  ) : FeeOptionsUiState

  data class ProceedingWithPreselectedFeeUiState(
    val transactionBaseAmount: BitcoinMoney,
    val fees: ImmutableMap<EstimatedTransactionPriority, Fee>,
    val selectedPriority: EstimatedTransactionPriority,
  ) : FeeOptionsUiState

  /**
   * Calculating fees for the transaction the user wants to assemble.
   */
  data object LoadingTransactionInfoUiState : FeeOptionsUiState

  /**
   * Fee estimation failures.
   */
  data class FeeEstimationErrorUiState(
    val error: FeeEstimationErrorUiError,
    val errorData: ErrorData,
  ) : FeeOptionsUiState
}

/**
 * Picks the fee option to select by default: [FASTEST] when every fee is the same, otherwise
 * [preferredPriority] when it is available, otherwise [THIRTY_MINUTES].
 *
 * Faster priorities can be missing, for example when the wallet can fund the 60-minute
 * transaction but not a faster one. Falls back to the fastest available priority so an option
 * is always selected.
 */
internal fun Map<EstimatedTransactionPriority, Fee>.defaultPriority(
  preferredPriority: EstimatedTransactionPriority?,
): EstimatedTransactionPriority {
  val priority = when {
    values.distinct().size == 1 -> FASTEST
    preferredPriority != null && preferredPriority in this -> preferredPriority
    else -> THIRTY_MINUTES
  }
  if (isEmpty() || priority in this) return priority
  return listOf(FASTEST, THIRTY_MINUTES, SIXTY_MINUTES).first { it in this }
}
