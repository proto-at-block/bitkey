package build.wallet.statemachine.transactions

import androidx.compose.runtime.*
import build.wallet.activity.Transaction
import build.wallet.activity.TransactionsActivityService
import build.wallet.activity.onChainDetails
import build.wallet.analytics.events.EventTracker
import build.wallet.analytics.v1.Action.ACTION_APP_ATTEMPT_SPEED_UP_TRANSACTION
import build.wallet.bdk.bindings.BdkError
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.explorer.BitcoinExplorer
import build.wallet.bitcoin.explorer.BitcoinExplorerType.Mempool
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.TransactionNote
import build.wallet.bitcoin.metadata.TransactionNoteService
import build.wallet.bitcoin.transactions.*
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Pending
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.*
import build.wallet.bitkey.account.Account
import build.wallet.bitkey.account.FullAccount
import build.wallet.compose.collections.immutableListOf
import build.wallet.compose.collections.immutableListOfNotNull
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.SpeedUpTransactionFeatureFlag
import build.wallet.feature.flags.TransactionNotesFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.logging.logFailure
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.money.exchange.CurrencyConverter
import build.wallet.money.formatter.MoneyDisplayFormatter
import build.wallet.money.formatter.amountDisplayText
import build.wallet.money.orZero
import build.wallet.partnerships.PartnershipTransaction
import build.wallet.platform.clipboard.ClipItem
import build.wallet.platform.clipboard.Clipboard
import build.wallet.platform.haptics.Haptics
import build.wallet.platform.haptics.HapticsEffect
import build.wallet.platform.random.uuid
import build.wallet.platform.web.InAppBrowserNavigator
import build.wallet.statemachine.core.*
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.form.FormMainContentModel.DataList
import build.wallet.statemachine.core.form.FormMainContentModel.DataList.Data
import build.wallet.statemachine.data.money.convertedOrNull
import build.wallet.statemachine.data.money.convertedOrZero
import build.wallet.statemachine.moneyhome.MoneyHomeAppSegment
import build.wallet.statemachine.transactions.TransactionDetailsUiStateMachineImpl.FeeLoadingError.GenericSpeedUpError
import build.wallet.statemachine.transactions.TransactionDetailsUiStateMachineImpl.UiState.*
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorContext
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiError
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiProps
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiStateMachine
import build.wallet.time.DateTimeFormatter
import build.wallet.time.DurationFormatter
import build.wallet.time.TimeZoneProvider
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.icon.*
import build.wallet.ui.model.toast.ToastModel
import com.github.michaelbull.result.getOr
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.toLocalDateTime

@BitkeyInject(ActivityScope::class)
class TransactionDetailsUiStateMachineImpl(
  private val bitcoinExplorer: BitcoinExplorer,
  private val timeZoneProvider: TimeZoneProvider,
  private val dateTimeFormatter: DateTimeFormatter,
  private val currencyConverter: CurrencyConverter,
  private val moneyDisplayFormatter: MoneyDisplayFormatter,
  private val clock: Clock,
  private val durationFormatter: DurationFormatter,
  private val eventTracker: EventTracker,
  private val bitcoinTransactionBumpabilityChecker: BitcoinTransactionBumpabilityChecker,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val feeBumpConfirmationUiStateMachine: FeeBumpConfirmationUiStateMachine,
  private val speedUpTransactionService: SpeedUpTransactionService,
  private val inAppBrowserNavigator: InAppBrowserNavigator,
  private val bitcoinWalletService: BitcoinWalletService,
  private val transactionsActivityService: TransactionsActivityService,
  private val clipboard: Clipboard,
  private val haptics: Haptics,
  private val feeEstimationErrorUiStateMachine: FeeEstimationErrorUiStateMachine,
  private val transactionNoteService: TransactionNoteService,
  private val transactionNoteEditUiStateMachine: TransactionNoteEditUiStateMachine,
  private val transactionNotesFeatureFlag: TransactionNotesFeatureFlag,
  private val speedUpTransactionFeatureFlag: SpeedUpTransactionFeatureFlag,
) : TransactionDetailsUiStateMachine {
  @Composable
  @Suppress("CyclomaticComplexMethod")
  override fun model(props: TransactionDetailsUiProps): ScreenModel {
    var uiState: UiState by remember {
      mutableStateOf(ShowingTransactionDetailUiState(props.transaction))
    }

    val transaction by remember(props.transaction.id) {
      transactionsActivityService.transactionById(props.transaction.id)
        .filterNotNull()
        .onEach {
          if (uiState is ShowingTransactionDetailUiState) {
            uiState = ShowingTransactionDetailUiState(it)
          }
        }
    }.collectAsState(props.transaction)

    val areTransactionNotesEnabled by remember {
      transactionNotesFeatureFlag.flagValue().map { it.isEnabled() }
    }.collectAsState(initial = transactionNotesFeatureFlag.isEnabled())

    return when (val state = uiState) {
      is SpeedingUpTransactionUiState ->
        feeBumpConfirmationUiStateMachine.model(
          FeeBumpConfirmationProps(
            account = props.account as FullAccount,
            speedUpTransactionDetails = state.speedUpTransactionDetails,
            onExit = { props.onClose() },
            psbt = state.psbt,
            newFeeRate = state.newFeeRate
          )
        )

      is ShowingTransactionDetailUiState -> {
        var isShowingEducationSheet by remember { mutableStateOf(false) }
        var isShowingNoteEditSheet by remember { mutableStateOf(false) }
        var isPreparingSpeedUp by remember { mutableStateOf(false) }
        var transactionIdCopiedToastId by remember { mutableStateOf<String?>(null) }
        val transactionId = remember(transaction.onChainDetails()?.id) {
          transaction.onChainDetails()?.id?.let(::BitcoinTransactionId)
        }

        // Observe the note from the database so edits are reflected here without
        // any manual refresh plumbing.
        val transactionNote: TransactionNote? by remember(
          areTransactionNotesEnabled,
          transactionId
        ) {
          when {
            areTransactionNotesEnabled && transactionId != null ->
              transactionNoteService.note(transactionId).map { result ->
                result
                  .logFailure { "Failed to load transaction note for transaction details." }
                  .getOr(null)
              }
            else -> flowOf(null)
          }
        }.collectAsState(initial = null)

        if (isPreparingSpeedUp) {
          val bitcoinTransaction = transaction.onChainDetails()
          bitcoinTransaction?.let {
            LaunchedEffect("loading-rates-and-getting-wallet") {
              prepareTransactionSpeedUp(
                account = props.account,
                transaction = bitcoinTransaction,
                onInsufficientFunds = { error ->
                  uiState = FeeEstimationErrorUiState(
                    error = FeeEstimationErrorUiError.InsufficientFunds,
                    cause = error
                  )
                },
                onSpendBelowDust = { error ->
                  uiState = FeeEstimationErrorUiState(
                    error = FeeEstimationErrorUiError.SpendBelowDust,
                    cause = error
                  )
                },
                onFailedToPrepareData = { error ->
                  uiState = FeeEstimationErrorUiState(
                    error = FeeEstimationErrorUiError.Generic,
                    cause = error
                  )
                },
                onFeeRateTooLow = { error ->
                  uiState = FeeEstimationErrorUiState(
                    error = FeeEstimationErrorUiError.FeeRateTooLow,
                    cause = error
                  )
                },
                onSuccessBumpingFee = { psbt, newFeeRate, details ->
                  uiState = SpeedingUpTransactionUiState(
                    psbt = psbt,
                    newFeeRate = newFeeRate,
                    speedUpTransactionDetails = details
                  )
                }
              )
            }
          }
        }

        val onSpeedUpTransaction: () -> Unit = remember {
          {
            eventTracker.track(ACTION_APP_ATTEMPT_SPEED_UP_TRANSACTION)
            isPreparingSpeedUp = true
          }
        }

        val transactionUrl =
          transaction.transactionUrl(bitcoinNetworkType = props.account.config.bitcoinNetworkType)

        val transactionDetailModel = bitcoinTransactionDetailModel(
          transaction = transaction,
          isLoading = isPreparingSpeedUp,
          onViewSpeedUpEducation = {
            isShowingEducationSheet = true
          },
          viewTransactionText = transactionUrl?.buttonText,
          onViewTransaction = {
            transactionUrl?.url?.let {
              inAppBrowserNavigator.open(
                url = it,
                onClose = {}
              )
            }
          },
          onClose = props.onClose,
          onSpeedUpTransaction = onSpeedUpTransaction,
          onTransactionIdCopy = {
            transactionIdCopiedToastId = uuid()
          },
          transactionNote = transactionNote,
          isShowingTransactionNote = areTransactionNotesEnabled && transactionId != null,
          onEditTransactionNote = {
            isShowingNoteEditSheet = true
          }
        ).asModalScreen()

        val transactionSpeedUpEducationModel = SheetModel(
          size = SheetSize.MIN40,
          onClosed = {
            isShowingEducationSheet = false
          },
          body = BitcoinTransactionSpeedUpEducationBodyModel(
            onSpeedUpTransaction = onSpeedUpTransaction,
            onClose = {
              isShowingEducationSheet = false
            }
          )
        )

        // Only composed while showing so draft state resets on each open.
        val transactionNoteEditModel = if (isShowingNoteEditSheet && transactionId != null) {
          transactionNoteEditUiStateMachine.model(
            TransactionNoteEditUiProps(
              transactionId = transactionId,
              existingNote = transactionNote,
              onClose = { isShowingNoteEditSheet = false }
            )
          )
        } else {
          null
        }

        transactionDetailModel.body.asRootScreen(
          bottomSheetModel = when {
            isShowingEducationSheet -> transactionSpeedUpEducationModel
            transactionNoteEditModel != null -> transactionNoteEditModel
            else -> null
          },
          toastModel = transactionIdCopiedToastId?.let {
            ToastModel(
              id = it,
              title = "Copied",
              leadingIcon = IconModel(
                icon = Icon.SmallIconCheckFilled,
                iconTint = IconTint.Success,
                iconSize = IconSize.Accessory
              ),
              iconStrokeColor = ToastModel.IconStrokeColor.White
            )
          }
        )
      }

      is FeeEstimationErrorUiState ->
        feeEstimationErrorUiStateMachine
          .model(
            FeeEstimationErrorUiProps(
              error = state.error,
              onBack = { uiState = ShowingTransactionDetailUiState(transaction) },
              errorData = feeBumpErrorData(state.cause),
              context = FeeEstimationErrorContext.SpeedUp
            )
          ).asModalScreen()
    }
  }

  /**
   * A simple wrapper around the transaction url to open and the button text for the button that
   * should trigger opening the url. This is needed as we may open mempool for an onchain transaction
   * or redirect to a partner for a partnership transaction.
   */
  private data class TransactionUrl(
    val url: String,
    val buttonText: String,
  )

  private fun Transaction.transactionUrl(bitcoinNetworkType: BitcoinNetworkType) =
    when (this) {
      is Transaction.BitcoinWalletTransaction -> TransactionUrl(
        url = bitcoinExplorer.getTransactionUrl(
          txId = details.id,
          network = bitcoinNetworkType,
          explorerType = Mempool
        ),
        buttonText = "View transaction"
      )

      is Transaction.PartnershipTransaction -> details.partnerTransactionUrl?.let {
        TransactionUrl(
          url = it,
          buttonText = "View in ${details.partnerInfo.name}"
        )
      } ?: bitcoinTransaction?.let {
        TransactionUrl(
          url = bitcoinExplorer.getTransactionUrl(
            txId = it.id,
            network = bitcoinNetworkType,
            explorerType = Mempool
          ),
          buttonText = "View transaction"
        )
      }
    }

  private suspend fun prepareTransactionSpeedUp(
    account: Account,
    transaction: BitcoinTransaction,
    onFailedToPrepareData: (Throwable) -> Unit,
    onInsufficientFunds: (Throwable) -> Unit,
    onSpendBelowDust: (Throwable) -> Unit,
    onFeeRateTooLow: (Throwable) -> Unit,
    onSuccessBumpingFee: (
      psbt: Psbt,
      newFeeRate: FeeRate,
      details: SpeedUpTransactionDetails,
    ) -> Unit,
  ) {
    speedUpTransactionService
      .prepareTransactionSpeedUp(account, transaction)
      .onSuccess { result ->
        onSuccessBumpingFee(result.psbt, result.newFeeRate, result.details)
      }
      .onFailure { error ->
        when (error) {
          SpeedUpTransactionError.InsufficientFunds -> onInsufficientFunds(BdkError.InsufficientFunds(null, null))
          SpeedUpTransactionError.FeeRateTooLow -> onFeeRateTooLow(BdkError.FeeRateTooLow(null, null))
          SpeedUpTransactionError.OutputBelowDustLimit -> onSpendBelowDust(BdkError.OutputBelowDustLimit(null, null))
          SpeedUpTransactionError.SpeedUpDisabled,
          SpeedUpTransactionError.FailedToPrepareData,
          SpeedUpTransactionError.TransactionNotReplaceable,
          SpeedUpTransactionError.VerificationFailed,
          -> onFailedToPrepareData(GenericSpeedUpError)
        }
      }
  }

  @Composable
  private fun partnershipTransactionFormContent(
    transaction: PartnershipTransaction,
  ): ImmutableList<FormMainContentModel> {
    val totalAmount = transaction.cryptoAmount?.let { BitcoinMoney.btc(it) }

    val fiatCurrency by fiatCurrencyPreferenceRepository.fiatCurrencyPreference.collectAsState()

    val totalFiatAmount = totalAmount?.let {
      convertedOrNull(
        converter = currencyConverter,
        fromAmount = totalAmount,
        toCurrency = fiatCurrency,
        atTime = transaction.created
      ) as FiatMoney?
    }

    val totalAmountTexts = totalAmount?.let {
      moneyDisplayFormatter.amountDisplayText(
        bitcoinAmount = totalAmount,
        fiatAmount = totalFiatAmount
      )
    }

    return immutableListOfNotNull(
      submittedTransactionStepper,
      FormMainContentModel.Divider,
      DataList(
        items = immutableListOf(
          Data(
            title = "Submitted",
            sideText = dateTimeFormatter.shortDateWithTime(
              localDateTime = transaction.created.toLocalDateTime(timeZoneProvider.current())
            )
          ).asTransactionDetailTypography()
        )
      ),
      totalAmountTexts?.let {
        DataList(
          items = immutableListOf(
            Data(
              title = "Amount",
              sideText = totalAmountTexts.primaryAmountText,
              secondarySideText = totalAmountTexts.secondaryAmountText
            ).asTransactionDetailTypography()
          )
        )
      }
    )
  }

  @Composable
  private fun bitcoinTransactionFormContent(
    transaction: BitcoinTransaction,
    feeBumpEnabled: Boolean,
    onViewSpeedUpEducation: () -> Unit,
    onTransactionIdCopy: () -> Unit,
    transactionNote: TransactionNote?,
    isShowingTransactionNote: Boolean,
    onEditTransactionNote: () -> Unit,
  ): ImmutableList<FormMainContentModel> {
    val coroutineScope = rememberStableCoroutineScope()

    val atTime = when (transaction.transactionType) {
      Incoming, UtxoConsolidation -> transaction.confirmationTime()
      Outgoing -> transaction.broadcastTime ?: transaction.confirmationTime()
    }

    val totalAmount = when (transaction.transactionType) {
      Incoming, UtxoConsolidation -> transaction.subtotal
      Outgoing -> transaction.total
    }

    val fiatCurrency by fiatCurrencyPreferenceRepository.fiatCurrencyPreference.collectAsState()

    val totalFiatAmount = convertedOrZero(
      converter = currencyConverter,
      fromAmount = totalAmount,
      toCurrency = fiatCurrency,
      atTime = atTime
    ) as FiatMoney

    val totalAmountTexts = moneyDisplayFormatter.amountDisplayText(
      bitcoinAmount = totalAmount,
      fiatAmount = totalFiatAmount
    )

    val subtotalFiatAmount = convertedOrNull(
      converter = currencyConverter,
      fromAmount = transaction.subtotal,
      toCurrency = fiatCurrency,
      atTime = atTime
    ) as FiatMoney?
    val subtotalAmountTexts = moneyDisplayFormatter.amountDisplayText(
      bitcoinAmount = transaction.subtotal,
      fiatAmount = subtotalFiatAmount
    )

    val transactionFee = transaction.fee.orZero()
    val transactionFeeFiat = convertedOrNull(
      converter = currencyConverter,
      fromAmount = transactionFee,
      toCurrency = fiatCurrency,
      atTime = atTime
    ) as FiatMoney?

    val transactionFeeAmountTexts = moneyDisplayFormatter.amountDisplayText(
      bitcoinAmount = transactionFee,
      fiatAmount = transactionFeeFiat
    )

    val confirmationData = when (val status = transaction.confirmationStatus) {
      is Confirmed -> Data(
        title = "Confirmed",
        sideText = dateTimeFormatter.shortDateWithTime(
          localDateTime = status.blockTime.timestamp.toLocalDateTime(timeZoneProvider.current())
        )
      ).asTransactionDetailTypography()

      is Pending -> pendingDataListItem(
        estimatedConfirmationTime = transaction.estimatedConfirmationTime,
        feeBumpEnabled = feeBumpEnabled,
        onViewSpeedUpEducation = onViewSpeedUpEducation
      )
    }

    val transactionDetails = DataList(
      items = when (transaction.transactionType) {
        Incoming -> immutableListOf(
          Data(
            title = "Amount",
            sideText = subtotalAmountTexts.primaryAmountText,
            secondarySideText = subtotalAmountTexts.secondaryAmountText
          ).asTransactionDetailTypography()
        )

        UtxoConsolidation -> {
          immutableListOf(
            Data(
              title = "UTXOs consolidated",
              sideText = "${transaction.inputs.size} → 1"
            ).asTransactionDetailTypography(),
            Data(
              title = "Consolidation cost",
              sideText = transactionFeeAmountTexts.primaryAmountText,
              secondarySideText = transactionFeeAmountTexts.secondaryAmountText
            ).asTransactionDetailTypography()
          )
        }

        Outgoing ->
          immutableListOf(
            Data(
              title = "Amount",
              sideText = subtotalAmountTexts.primaryAmountText,
              secondarySideText = subtotalAmountTexts.secondaryAmountText
            ).asTransactionDetailTypography(),
            Data(
              title = "Network fees",
              sideText = transactionFeeAmountTexts.primaryAmountText,
              secondarySideText = transactionFeeAmountTexts.secondaryAmountText
            ).asTransactionDetailTypography()
          )
      },
      total = run {
        val shouldDisplayTotal = transaction.transactionType == Outgoing
        Data(
          title = "Total",
          sideText = totalAmountTexts.primaryAmountText,
          sideTextType = Data.SideTextType.BODY2BOLD,
          secondarySideText = totalAmountTexts.secondaryAmountText
        ).asTransactionDetailTypography(
          titleTextType = Data.TitleTextType.BODY1REGULAR,
          sideTextType = Data.SideTextType.BODY1REGULAR,
          secondarySideTextType = Data.SideTextType.BODY2REGULAR
        ).takeIf { shouldDisplayTotal }
      }
    )

    val stepper = when (transaction.confirmationStatus) {
      Pending -> processingTransactionStepper
      is Confirmed -> completeTransactionStepper
    }

    return immutableListOfNotNull(
      stepper,
      FormMainContentModel.Divider,
      confirmationData?.let { DataList(items = immutableListOf(it)) },
      DataList(
        items = immutableListOf(
          Data(
            title = "Transaction ID",
            sideText = transaction.truncatedId(),
            onClick = {
              clipboard.setItem(ClipItem.PlainText(transaction.id))
              coroutineScope.launch {
                haptics.vibrate(HapticsEffect.LightClick)
              }
              onTransactionIdCopy()
            },
            endIcon = Icon.Copy,
            endIconTint = IconTint.Foreground
          ).asTransactionDetailTypography()
        )
      ),
      transactionNoteDataList(
        transactionNote = transactionNote,
        onEditTransactionNote = onEditTransactionNote
      ).takeIf { isShowingTransactionNote },
      transactionDetails
    )
  }

  private fun pendingDataListItem(
    estimatedConfirmationTime: Instant?,
    feeBumpEnabled: Boolean,
    onViewSpeedUpEducation: () -> Unit,
  ): Data? {
    if (estimatedConfirmationTime == null) {
      return null
    }

    return estimatedConfirmationTime.let { confirmationTime ->
      val currentTime = clock.now()
      if (confirmationTime < currentTime) {
        Data(
          title = "Should have arrived by",
          sideText =
            dateTimeFormatter.shortDateWithTime(
              localDateTime = confirmationTime.toLocalDateTime(timeZoneProvider.current())
            ),
          sideTextTreatment = Data.SideTextTreatment.STRIKETHROUGH,
          sideTextType = Data.SideTextType.REGULAR,
          secondarySideText = "${
            durationFormatter.formatWithAlphabet(
              currentTime - confirmationTime
            )
          } late",
          secondarySideTextType = Data.SideTextType.BOLD,
          secondarySideTextTreatment = Data.SideTextTreatment.WARNING,
          explainer =
            Data.Explainer(
              title = "Speed up transaction?",
              subtitle = "You can speed up this transaction by increasing the network fee.",
              showTopDivider = true,
              iconButton = IconButtonModel(
                iconModel = IconModel(
                  icon = Icon.Information,
                  iconSize = IconSize.Accessory,
                  iconBackgroundType = IconBackgroundType.Circle(
                    circleSize = IconSize.Accessory
                  ),
                  iconTint = IconTint.Foreground,
                  iconOpacity = 0.20f
                ),
                testTag = "transaction-detail-speed-up-education",
                onClick = StandardClick(onViewSpeedUpEducation)
              )
            ).takeIf { feeBumpEnabled }
        ).asTransactionDetailTypography()
      } else {
        Data(
          title = "Arrival time",
          sideText =
            dateTimeFormatter.shortDateWithTime(
              localDateTime = confirmationTime.toLocalDateTime(timeZoneProvider.current())
            )
        ).asTransactionDetailTypography()
      }
    }
  }

  @Composable
  private fun bitcoinTransactionDetailModel(
    transaction: Transaction,
    isLoading: Boolean,
    viewTransactionText: String?,
    onViewTransaction: () -> Unit,
    onClose: () -> Unit,
    onSpeedUpTransaction: () -> Unit,
    onViewSpeedUpEducation: () -> Unit,
    onTransactionIdCopy: () -> Unit,
    transactionNote: TransactionNote?,
    isShowingTransactionNote: Boolean,
    onEditTransactionNote: () -> Unit,
  ): TransactionDetailModel {
    val transactionsData by remember { bitcoinWalletService.transactionsData() }.collectAsState()

    val allUtxos = remember(transactionsData) { transactionsData?.utxos?.all.orEmpty() }
    val walletUnspentOutputs = remember(allUtxos) { allUtxos.toImmutableList() }
    // Collected so that turning speed-up off hides the button on a screen that's already open.
    val isSpeedUpEnabled by remember {
      speedUpTransactionFeatureFlag.flagValue().map { it.isEnabled() }
    }.collectAsState(initial = speedUpTransactionFeatureFlag.isEnabled())
    val onchainDetails = transaction.onChainDetails()
    val feeBumpEnabled = isSpeedUpEnabled &&
      onchainDetails?.let {
        bitcoinTransactionBumpabilityChecker.isBumpable(
          transaction = it,
          walletUnspentOutputs = walletUnspentOutputs
        )
      } ?: false
    return TransactionDetailModel(
      feeBumpEnabled = feeBumpEnabled,
      formHeaderModel = when (transaction.onChainDetails()?.confirmationStatus ?: Pending) {
        is Pending -> pendingFormHeaderModel(
          // Some transactions may not have an estimate confirmation time, if they don't, we don't
          // attempt to show "Transaction delayed", just "Transaction pending".
          isLate = transaction.onChainDetails()?.isLate(clock) == true,
          transaction = transaction
        )

        is Confirmed -> confirmedFormHeaderModel(
          transaction = transaction
        )
      },
      isLoading = isLoading,
      viewTransactionText = viewTransactionText,
      onViewTransaction = onViewTransaction,
      onClose = onClose,
      onSpeedUpTransaction = onSpeedUpTransaction,
      content = when (transaction) {
        is Transaction.BitcoinWalletTransaction -> bitcoinTransactionFormContent(
          transaction = transaction.details,
          feeBumpEnabled = feeBumpEnabled,
          onViewSpeedUpEducation = onViewSpeedUpEducation,
          onTransactionIdCopy = onTransactionIdCopy,
          transactionNote = transactionNote,
          isShowingTransactionNote = isShowingTransactionNote,
          onEditTransactionNote = onEditTransactionNote
        )

        is Transaction.PartnershipTransaction -> if (transaction.bitcoinTransaction != null) {
          bitcoinTransactionFormContent(
            transaction = requireNotNull(transaction.bitcoinTransaction),
            feeBumpEnabled = feeBumpEnabled,
            onViewSpeedUpEducation = onViewSpeedUpEducation,
            onTransactionIdCopy = onTransactionIdCopy,
            transactionNote = transactionNote,
            isShowingTransactionNote = isShowingTransactionNote,
            onEditTransactionNote = onEditTransactionNote
          )
        } else {
          partnershipTransactionFormContent(
            transaction = transaction.details
          )
        }
      }
    )
  }

  private fun feeBumpErrorData(cause: Throwable?): ErrorData =
    ErrorData(
      segment = MoneyHomeAppSegment.Transactions,
      actionDescription = "Speeding up an on-chain transaction",
      cause = cause ?: IllegalStateException("Unknown fee bump error")
    )

  private sealed interface UiState {
    /**
     * Customer is viewing transaction details.
     */
    data class ShowingTransactionDetailUiState(val transaction: Transaction) : UiState

    /**
     * Customer is showing speed up confirmation flow.
     */
    data class SpeedingUpTransactionUiState(
      val psbt: Psbt,
      val newFeeRate: FeeRate,
      val speedUpTransactionDetails: SpeedUpTransactionDetails,
    ) : UiState

    /**
     * Represents any fee estimation error while preparing a speed-up.
     */
    data class FeeEstimationErrorUiState(
      val error: FeeEstimationErrorUiError,
      val cause: Throwable?,
    ) : UiState
  }

  /**
   * Describes different ways loading fees can fail when speeding up a transaction.
   */
  sealed class FeeLoadingError : Error() {
    /**
     * Generic error when preparing transaction speed-up data fails.
     *
     * This can occur when required transaction data is missing or when the transaction
     * cannot be replaced (e.g., does not support RBF).
     */
    data object GenericSpeedUpError : FeeLoadingError()
  }
}
