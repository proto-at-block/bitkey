package build.wallet.statemachine.send

import androidx.compose.runtime.*
import bitkey.account.isW3Hardware
import bitkey.ui.verification.TxVerificationAppSegment
import bitkey.verification.TxVerificationApproval
import bitkey.verification.TxVerificationService
import bitkey.verification.VerificationRequiredError
import build.wallet.analytics.events.screen.id.SendEventTrackerScreenId
import build.wallet.analytics.events.screen.id.TxVerificationEventTrackerScreenId
import build.wallet.availability.AppFunctionalityService
import build.wallet.availability.FunctionalityFeatureStates
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkError.InsufficientFunds
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.sendAllBaseAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.TransactionPriorityPreference
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitkey.factor.SigningFactor
import build.wallet.bitkey.factor.SigningFactor.F8e
import build.wallet.bitkey.factor.SigningFactor.Hardware
import build.wallet.changecommitment.*
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.coroutines.flow.ConfirmationState
import build.wallet.coroutines.scopes.mapAsStateFlow
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.ensureNotNull
import build.wallet.feature.flags.TxVerificationFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.limit.DailySpendingLimitStatus
import build.wallet.limit.MobilePayData
import build.wallet.limit.MobilePayService
import build.wallet.logging.logError
import build.wallet.logging.logFailure
import build.wallet.logging.logWarn
import build.wallet.money.BitcoinMoney
import build.wallet.statemachine.changecommitment.ChangeCommitmentAuthorizationUiStateMachine
import build.wallet.statemachine.core.*
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.RenderContext
import build.wallet.statemachine.send.TransferConfirmationUiState.*
import build.wallet.statemachine.send.TransferConfirmationUiState.ErrorUiState.*
import build.wallet.statemachine.send.TransferConfirmationUiState.ViewingTransferConfirmationUiState.SheetState.*
import build.wallet.statemachine.send.fee.FeeOptionListProps
import build.wallet.statemachine.send.fee.FeeOptionListUiStateMachine
import build.wallet.statemachine.send.hardwareconfirmation.HardwareConfirmationContent
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcSessionUiProps
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcSessionUiStateMachine
import build.wallet.statemachine.transactions.TransactionDetails
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Companion.BitkeyInteractionButtonModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import com.github.michaelbull.result.*
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.ionspin.kotlin.bignum.integer.toBigInteger
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toImmutableMap

@BitkeyInject(ActivityScope::class)
class TransferConfirmationUiStateMachineImpl(
  private val transactionDetailsCardUiStateMachine: TransactionDetailsCardUiStateMachine,
  private val signTransactionNfcSessionUiStateMachine: SignTransactionNfcSessionUiStateMachine,
  private val transactionPriorityPreference: TransactionPriorityPreference,
  private val feeOptionListUiStateMachine: FeeOptionListUiStateMachine,
  private val bitcoinWalletService: BitcoinWalletService,
  private val mobilePayService: MobilePayService,
  private val changeCommitmentAuthorizationUiStateMachine:
    ChangeCommitmentAuthorizationUiStateMachine,
  private val appFunctionalityService: AppFunctionalityService,
  private val accountConfigService: bitkey.account.AccountConfigService,
  private val txVerificationService: TxVerificationService,
  private val txVerificationFeatureFlag: TxVerificationFeatureFlag,
) : TransferConfirmationUiStateMachine {
  @Composable
  override fun model(props: TransferConfirmationUiProps): ScreenModel {
    val scope = rememberStableCoroutineScope()

    var uiState: TransferConfirmationUiState by remember {
      mutableStateOf(CreatingAppSignedPsbtUiState)
    }

    var selectedPriority: EstimatedTransactionPriority by remember {
      mutableStateOf(props.selectedPriority)
    }

    var appSignedPsbts: Map<EstimatedTransactionPriority, Psbt> by remember {
      mutableStateOf(persistentMapOf())
    }

    val isW3 = accountConfigService.activeOrDefaultConfig().value.isW3Hardware

    val mobilePayAvailability by remember {
      appFunctionalityService.status
        .mapAsStateFlow(scope) { it.featureStates.mobilePay }
    }.collectAsState()

    val mobilePayData by mobilePayService.mobilePayData.collectAsState()
    val spendingLimit = (mobilePayData as? MobilePayData.MobilePayEnabledData)?.activeSpendingLimit
    val selectedPsbt = appSignedPsbts[selectedPriority]

    val requiredSigner by remember(mobilePayAvailability, mobilePayData, selectedPsbt) {
      derivedStateOf { requiredSignerFor(selectedPsbt, mobilePayAvailability) }
    }

    when (val state = uiState) {
      is CheckVerificationUiState -> CheckVerificationStateEffect(
        props = props,
        state = state,
        setUiState = { uiState = it }
      )
      is VerifyingTransactionUiState -> VerifyTransactionEffect(
        state = state,
        setUiState = { uiState = it }
      )
      is RequestHardwareGrantUiState -> RequestHardwareGrantEffect(
        state = state,
        setUiState = { uiState = it }
      )
      is BroadcastingTransactionUiState ->
        BroadcastingTransactionEffect(
          props = props,
          state = state,
          selectedPriority = selectedPriority,
          onBdkError = { error ->
            uiState = ReceivedBdkErrorUiState(error)
          }
        )
      else -> Unit
    }

    return when (val state = uiState) {
      is SigningWithServerUiState -> SigningWithServer(
        psbt = state.appSignedPsbt,
        grant = state.grant,
        mobilePayService = mobilePayService,
        authorizationUiStateMachine = changeCommitmentAuthorizationUiStateMachine,
        onSignSuccess = { signed -> uiState = BroadcastingTransactionUiState(signed, F8e) },
        onSignError = { error ->
          uiState = when (error) {
            ChangeCommitmentRegistrationError.Cancelled ->
              ViewingTransferConfirmationUiState(state.appSignedPsbt, state.grant)
            ChangeCommitmentSigningError.AccountChanged -> ReceivedBdkErrorUiState(error)
            else -> ReceivedServerSigningErrorUiState(state.appSignedPsbt, state.grant)
          }
        },
        onCancel = {
          uiState = ViewingTransferConfirmationUiState(state.appSignedPsbt, state.grant)
        }
      )
      is BroadcastingTransactionUiState ->
        LoadingBodyModel(
          title = "Initiating transfer...",
          onBack = {
            // F8e may already have published the transaction, and rebuilding would start from
            // default coin selection again, which could spend different coins. Return to the
            // cached PSBT for the selected fee instead. Broadcasting is only reachable after
            // confirming one of them, so it is always present.
            uiState = CheckVerificationUiState(appSignedPsbts.getValue(selectedPriority))
          },
          id = SendEventTrackerScreenId.SEND_SIGNING_AND_BROADCASTING_LOADING,
          eventTrackerShouldTrack = false
        ).asModalScreen()
      is CreatingAppSignedPsbtUiState ->
        if (props.preBuiltPsbts != null) {
          UsePreBuiltPsbts(
            props = props,
            selectedPriority = selectedPriority,
            onSuccess = { psbts ->
              appSignedPsbts = psbts
              val psbt = psbts[selectedPriority]
                ?: error("This callback should not be invoked without selected priority, this shouldn't happen")
              uiState = CheckVerificationUiState(psbt)
            }
          )
        } else {
          CreatingAppSignedPsbt(
            bitcoinWalletService = bitcoinWalletService,
            props = props,
            selectedPriority = selectedPriority,
            onAppSignSuccess = { psbts ->
              appSignedPsbts = psbts
              val psbt = psbts[selectedPriority]
                ?: error("This callback should not be invoked without selected priority, this shouldn’t happen")
              uiState = CheckVerificationUiState(psbt)
            },
            onAppSignError = { cause ->
              logError(throwable = cause) { "Unable to sign PSBT" }
              uiState = ReceivedBdkErrorUiState(cause)
            },
            onPsbtCreateError = { error ->
              props.logPsbtCreateError(error)
              val reportedError = props.reportablePsbtCreateError(error)
              uiState =
                when (error) {
                  is InsufficientFunds -> ReceivedInsufficientFundsErrorUiState(reportedError)
                  else -> ReceivedBdkErrorUiState(reportedError)
                }
            }
          )
        }
      is CheckVerificationUiState, is RequestHardwareGrantUiState -> LoadingBodyModel(
        onBack = props.onBack,
        id = null,
        eventTrackerShouldTrack = false
      ).asModalScreen()
      is ConfirmVerificationUiState -> VerifyConfirmation(
        onBack = props.onBack,
        onContinue = {
          uiState = VerifyingTransactionUiState(
            psbt = state.psbt
          )
        }
      ).asModalScreen()
      is VerifyingTransactionUiState -> LoadingBodyModel(
        title = "Waiting for verification...",
        onBack = props.onBack,
        id = null,
        eventTrackerShouldTrack = false,
        primaryButton = ButtonModel(
          text = "Resend Email",
          onClick = StandardClick {
            uiState = ConfirmVerificationUiState(state.psbt)
          },
          size = ButtonModel.Size.Footer
        ),
        secondaryButton = ButtonModel(
          text = "Cancel verification",
          onClick = StandardClick {
            uiState = CanceledVerificationUiState
          },
          treatment = ButtonModel.Treatment.SecondaryDestructive,
          size = ButtonModel.Size.Footer
        )
      ).asModalScreen()
      is RejectedConfirmationUiState -> TransactionCanceledBodyModel(
        id = TxVerificationEventTrackerScreenId.VERIFICATION_REJECTED,
        onExit = props.onBack
      ).asModalScreen()
      is ExpiredConfirmationUiState -> TransactionCanceledBodyModel(
        id = TxVerificationEventTrackerScreenId.VERIFICATION_EXPIRED,
        onExit = props.onBack
      ).asModalScreen()
      is VerificationErrorUiState -> ErrorFormBodyModel(
        errorData = state.error,
        title = "We couldn't verify this transaction",
        subline = "Please try again later.",
        primaryButton = ButtonDataModel(text = "Got it", onClick = props.onExit),
        eventTrackerScreenId = TxVerificationEventTrackerScreenId.VERIFICATION_ERROR
      ).asModalScreen()
      is CanceledVerificationUiState -> TransactionCanceledBodyModel(
        id = TxVerificationEventTrackerScreenId.VERIFICATION_CANCELED,
        onExit = props.onBack
      ).asModalScreen()
      is ReceivedBdkErrorUiState ->
        ErrorFormBodyModel(
          title = "We couldn’t send this transaction",
          subline = "We are looking into this. Please try again later.",
          primaryButton = ButtonDataModel(text = "Done", onClick = props.onExit),
          errorData = ErrorData(
            segment = SendAppSegment,
            actionDescription = "Sending bitcoin transaction",
            cause = state.errorDataCause
          ),
          eventTrackerScreenId = null
        ).asModalScreen()
      is ReceivedInsufficientFundsErrorUiState ->
        ErrorFormBodyModel(
          title = "We couldn’t send this transaction",
          subline = "The amount you are trying to send is too high. Please decrease the amount and try again.",
          primaryButton = ButtonDataModel(text = "Go Back", onClick = props.onBack),
          errorData = ErrorData(
            segment = SendAppSegment,
            actionDescription = "Creating bitcoin transaction PSBT",
            cause = state.errorDataCause
          ),
          eventTrackerScreenId = null
        ).asModalScreen()
      is ReceivedServerSigningErrorUiState ->
        ReceivedServerSigningErrorBodyModel(
          onExit = props.onExit,
          onContinue = {
            uiState =
              SigningWithHardwareUiState(
                appSignedPsbt = state.appSignedPsbt,
                grant = state.grant
              )
          }
        ).asModalScreen()
      is SigningWithHardwareUiState ->
        signTransactionNfcSessionUiStateMachine.model(
          SignTransactionNfcSessionUiProps(
            account = props.account,
            psbt = state.appSignedPsbt,
            onBack = {
              uiState = ViewingTransferConfirmationUiState(
                appSignedPsbt = state.appSignedPsbt
              )
            },
            onSuccess = { signedPsbt ->
              uiState = BroadcastingTransactionUiState(
                twoOfThreeSignedPsbt = signedPsbt,
                cosigner = Hardware
              )
            },
            // onError uses default - shows NFC-specific error UI internally
            confirmationContent = HardwareConfirmationContent.SendTransaction.copy(
              recipientAddress = props.recipientAddress
            )
          )
        )
      is ViewingTransferConfirmationUiState ->
        ViewConfirmation(
          props = props,
          state = state,
          isW3 = isW3,
          selectedPriority = selectedPriority,
          requiredSigner = requiredSigner,
          onConfirm = {
            uiState =
              if (requiredSigner == F8e && spendingLimit != null) {
                SigningWithServerUiState(
                  appSignedPsbt = state.appSignedPsbt,
                  grant = state.grant
                )
              } else {
                SigningWithHardwareUiState(
                  appSignedPsbt = state.appSignedPsbt,
                  grant = state.grant
                )
              }
          },
          onNetworkFees = {
            uiState = state.copy(sheetState = InfoSheet)
          },
          // only enable this handler when we have a psbt for each fee option
          onArrivalTime =
            when (canChangeArrivalTime(props, appSignedPsbts)) {
              true -> {
                { uiState = state.copy(sheetState = FeeSelectionSheet) }
              }
              false -> null
            },
          onCloseSheet = {
            uiState = state.copy(sheetState = Hidden)
          },
          onFeeOptionSelected = { priority: EstimatedTransactionPriority ->
            val psbt =
              appSignedPsbts[priority]
                ?: error("Unable to select psbt from map, this shouldn’t happen")
            uiState = if (txVerificationFeatureFlag.isEnabled()) {
              CheckVerificationUiState(psbt)
            } else {
              ViewingTransferConfirmationUiState(appSignedPsbt = psbt)
            }
            selectedPriority = priority
          }
        )
    }
  }

  private fun requiredSignerFor(
    psbt: Psbt?,
    availability: FunctionalityFeatureStates.FeatureState,
  ): SigningFactor {
    if (psbt == null) return Hardware
    val status = mobilePayService.getDailySpendingLimitStatus(
      transactionAmount = psbt.amountBtc + psbt.fee.amount
    )
    return when (availability) {
      FunctionalityFeatureStates.FeatureState.Available -> when (status) {
        DailySpendingLimitStatus.RequiresHardware -> Hardware
        DailySpendingLimitStatus.MobilePayAvailable -> F8e
      }
      else -> Hardware
    }
  }

  private data class ReceivedServerSigningErrorBodyModel(
    val onExit: () -> Unit,
    val onContinue: () -> Unit,
  ) : FormBodyModel(
      id = SendEventTrackerScreenId.SEND_SERVER_SIGNING_ERROR,
      toolbar = ToolbarModel(leadingAccessory = BackAccessory(onExit)),
      eventTrackerContext = null,
      onBack = onExit,
      header =
        FormHeaderModel(
          icon = Icon.LargeIconWarningFilled,
          headline = "We couldn’t send this as a mobile-only transaction",
          subline = "Please use your hardware device to confirm this transaction.",
          alignment = FormHeaderModel.Alignment.LEADING
        ),
      primaryButton =
        BitkeyInteractionButtonModel(
          text = "Continue",
          size = ButtonModel.Size.Footer,
          onClick = StandardClick(onContinue)
        ),
      renderContext = RenderContext.Screen,
      eventTrackerShouldTrack = false
    )

  @Composable
  private fun BroadcastingTransactionEffect(
    props: TransferConfirmationUiProps,
    state: BroadcastingTransactionUiState,
    selectedPriority: EstimatedTransactionPriority,
    onBdkError: (Throwable) -> Unit,
  ) {
    val currentOnBdkError by rememberUpdatedState(onBdkError)
    LaunchedEffect("broadcasting-txn") {
      bitcoinWalletService
        .broadcast(
          psbt = state.twoOfThreeSignedPsbt,
          estimatedTransactionPriority = selectedPriority
        )
        .onSuccess {
          transactionPriorityPreference.set(selectedPriority)
          props.onTransferInitiated(state.twoOfThreeSignedPsbt, selectedPriority)
        }
        .logFailure { "Error broadcasting regular transaction." }
        .onFailure { error ->
          when (state.cosigner) {
            Hardware -> currentOnBdkError(error)
            F8e -> {
              // On failure, the Server already published the transaction, so no user error is
              // presented. This can happen due to user-configured server settings or network
              // that are unrelated to the broadcast done by the Server.
              bitcoinWalletService.sync()
              transactionPriorityPreference.set(props.selectedPriority)
              props.onTransferInitiated(state.twoOfThreeSignedPsbt, selectedPriority)
            }
          }
        }
    }
  }

  @Composable
  private fun CheckVerificationStateEffect(
    props: TransferConfirmationUiProps,
    state: CheckVerificationUiState,
    setUiState: (TransferConfirmationUiState) -> Unit,
  ) {
    val currentSetUiState by rememberUpdatedState(setUiState)
    LaunchedEffect("Check verification", state.psbt.id) {
      currentSetUiState(
        when {
          !txVerificationFeatureFlag.isEnabled() -> ViewingTransferConfirmationUiState(appSignedPsbt = state.psbt)
          txVerificationService.isVerificationRequired(
            state.psbt.amountBtc + state.psbt.fee.amount,
            props.exchangeRates
          ) -> ConfirmVerificationUiState(psbt = state.psbt)
          else -> RequestHardwareGrantUiState(psbt = state.psbt)
        }
      )
    }
  }

  @Composable
  private fun RequestHardwareGrantEffect(
    state: RequestHardwareGrantUiState,
    setUiState: (TransferConfirmationUiState) -> Unit,
  ) {
    val currentSetUiState by rememberUpdatedState(setUiState)
    LaunchedEffect("Request hardware grant", state.psbt.id) {
      txVerificationService.requestGrant(state.psbt)
        .onFailure { error ->
          if (error is VerificationRequiredError) {
            logWarn {
              "Verification required for transaction by server. Redirecting user to verification confirmation"
            }
            currentSetUiState(ConfirmVerificationUiState(psbt = state.psbt))
          } else {
            logError(throwable = error) { "Failed to request hardware grant" }
            currentSetUiState(
              VerificationErrorUiState(
                error = ErrorData(
                  segment = TxVerificationAppSegment.Transaction,
                  actionDescription = "Requesting a hardware grant from server",
                  cause = error
                )
              )
            )
          }
        }
        .onSuccess { grant ->
          currentSetUiState(
            ViewingTransferConfirmationUiState(
              appSignedPsbt = state.psbt,
              grant = grant
            )
          )
        }
    }
  }

  @Composable
  private fun VerifyTransactionEffect(
    state: VerifyingTransactionUiState,
    setUiState: (TransferConfirmationUiState) -> Unit,
  ) {
    val currentSetUiState by rememberUpdatedState(setUiState)
    LaunchedEffect("verify", state.psbt.id) {
      txVerificationService.requestVerification(state.psbt)
        .onFailure { error ->
          currentSetUiState(
            VerificationErrorUiState(
              error = ErrorData(
                segment = TxVerificationAppSegment.Transaction,
                actionDescription = "Requesting verification from server",
                cause = error
              )
            )
          )
        }
        .get()
        ?.collect { confirmationState ->
          when (confirmationState) {
            is ConfirmationState.Confirmed -> {
              currentSetUiState(
                ViewingTransferConfirmationUiState(
                  appSignedPsbt = state.psbt,
                  grant = confirmationState.data
                )
              )
            }
            ConfirmationState.Rejected -> {
              currentSetUiState(RejectedConfirmationUiState)
            }
            ConfirmationState.Expired -> {
              currentSetUiState(ExpiredConfirmationUiState)
            }
            ConfirmationState.Pending -> {
              // No-op - Waiting for verification to complete
            }
          }
        }
    }
  }

  @Composable
  private fun ViewConfirmation(
    props: TransferConfirmationUiProps,
    state: ViewingTransferConfirmationUiState,
    selectedPriority: EstimatedTransactionPriority,
    requiredSigner: SigningFactor,
    isW3: Boolean,
    onConfirm: () -> Unit,
    onNetworkFees: () -> Unit,
    onArrivalTime: (() -> Unit)?,
    onCloseSheet: () -> Unit,
    onFeeOptionSelected: (EstimatedTransactionPriority) -> Unit,
  ): ScreenModel {
    val transferBitcoinAmount = BitcoinMoney.sats(state.appSignedPsbt.amountSats.toBigInteger())
    val feeBitcoinAmount = state.appSignedPsbt.fee

    val transactionDetails = TransactionDetails.Regular(
      transferAmount = transferBitcoinAmount,
      feeAmount = feeBitcoinAmount.amount,
      estimatedTransactionPriority = selectedPriority
    )

    val transactionDetailsCard = transactionDetailsCardUiStateMachine.model(
      props = TransactionDetailsCardUiProps(
        transactionDetails = transactionDetails,
        exchangeRates = props.exchangeRates,
        variant = props.variant
      )
    )

    val variant = props.variant
    val requiresHardware = requiredSigner == Hardware

    return TransferConfirmationScreenModel(
      onBack = props.onBack,
      variant = variant,
      recipientAddress = props.recipientAddress,
      transactionDetails = transactionDetailsCard,
      requiresHardware = requiresHardware,
      confirmButtonEnabled = true,
      onConfirmClick = onConfirm,
      onNetworkFeesClick = onNetworkFees,
      onArrivalTimeClick = if (variant is TransferConfirmationScreenVariant.Sell) {
        null
      } else {
        onArrivalTime
      },
      requiresHardwareReview = isW3 && requiresHardware
    ).asModalFullScreen(
      bottomSheetModel = when (state.sheetState) {
        InfoSheet -> SheetModel(
          onClosed = onCloseSheet,
          body = NetworkFeesInfoSheetModel(onBack = onCloseSheet)
        )
        FeeSelectionSheet -> SheetModel(
          onClosed = onCloseSheet,
          body = FeeSelectionSheetModel(
            onBack = onCloseSheet,
            feeOptionList = feeOptionListUiStateMachine.model(
              props = FeeOptionListProps(
                transactionBaseAmount = feeSheetBaseAmount(props, state.appSignedPsbt),
                exchangeRates = props.exchangeRates,
                fees = props.fees,
                defaultPriority = selectedPriority,
                selectedOutPoints = props.selectedOutPoints,
                onOptionSelected = onFeeOptionSelected
              )
            )
          )
        )
        Hidden -> null
      }
    )
  }
}

private sealed interface TransferConfirmationUiState {
  /**
   * Creating an unsigned psbt to start the confirmation flow
   */
  data object CreatingAppSignedPsbtUiState : TransferConfirmationUiState

  /**
   * Loading screen while checking if the transaction requires verification.
   */
  data class CheckVerificationUiState(
    val psbt: Psbt,
  ) : TransferConfirmationUiState

  /**
   * Notification to the user that the transaction requires verification.
   */
  data class ConfirmVerificationUiState(
    val psbt: Psbt,
  ) : TransferConfirmationUiState

  /**
   * Loading screen while requesting and waiting for the user to verify the transaction.
   */
  data class VerifyingTransactionUiState(
    val psbt: Psbt,
  ) : TransferConfirmationUiState

  /**
   * Loading screen while requesting a hardware grant from the server to sign with hardware.
   */
  data class RequestHardwareGrantUiState(
    val psbt: Psbt,
  ) : TransferConfirmationUiState

  /**
   * Transaction canceled notification when the user has indicated a problem during verification.
   */
  data object RejectedConfirmationUiState : TransferConfirmationUiState

  /**
   * Transaction canceled notification when the user has not completed verification in time.
   */
  data object ExpiredConfirmationUiState : TransferConfirmationUiState

  /**
   * Transaction canceled notification when the user has explicitly canceled the verification.
   */
  data object CanceledVerificationUiState : TransferConfirmationUiState

  /**
   * Error state shown if verification fails due to an unexpected error.
   */
  data class VerificationErrorUiState(val error: ErrorData) : TransferConfirmationUiState

  /**
   * Viewing transfer confirmation with info of transfer
   *
   * @property appSignedPsbt - the app-signed psbt associated with the transfer
   */
  data class ViewingTransferConfirmationUiState(
    val appSignedPsbt: Psbt,
    val grant: TxVerificationApproval? = null,
    val sheetState: SheetState = Hidden,
  ) : TransferConfirmationUiState {
    sealed interface SheetState {
      data object Hidden : SheetState

      data object InfoSheet : SheetState

      data object FeeSelectionSheet : SheetState
    }
  }

  /**
   * Signing the psbt via hardware
   *
   * @property appSignedPsbt - the app-signed psbt associated with the transfer
   */
  data class SigningWithHardwareUiState(
    val appSignedPsbt: Psbt,
    val grant: TxVerificationApproval?,
  ) : TransferConfirmationUiState

  /**
   * Signing the psbt via server
   *
   * @property appSignedPsbt - the psbt to be signed
   */
  data class SigningWithServerUiState(
    val appSignedPsbt: Psbt,
    val grant: TxVerificationApproval?,
  ) : TransferConfirmationUiState

  /**
   * Broadcasting the transaction
   *
   * @property twoOfThreeSignedPsbt - a psbt signed via app & (hardware | server)
   * @property cosigner - the factor (hardware or server) that co-signed with the app
   */
  data class BroadcastingTransactionUiState(
    val twoOfThreeSignedPsbt: Psbt,
    val cosigner: SigningFactor,
  ) : TransferConfirmationUiState

  sealed interface ErrorUiState : TransferConfirmationUiState {
    /**
     * Not enough funds to generate a transfer
     */
    data class ReceivedInsufficientFundsErrorUiState(
      val error: Throwable,
    ) : ErrorUiState {
      val errorDataCause: Throwable = error.redactBdkErrorDataCause()
    }

    /**
     * Received a BDK error while creating, signing or broadcasting the psbt
     */
    data class ReceivedBdkErrorUiState(
      val error: Throwable,
    ) : ErrorUiState {
      val errorDataCause: Throwable = error.redactBdkErrorDataCause()
    }

    /**
     * Received a server signing error
     *
     * @property appSignedPsbt - the app-signed psbt sent to be signed
     */
    data class ReceivedServerSigningErrorUiState(
      val appSignedPsbt: Psbt,
      val grant: TxVerificationApproval?,
    ) : ErrorUiState
  }
}

private fun Throwable.redactBdkErrorDataCause(): Throwable =
  when (this) {
    is BdkError -> Error(toString())
    else -> this
  }

private fun Map<EstimatedTransactionPriority, Psbt?>.filterNotNull():
  Map<EstimatedTransactionPriority, Psbt> =
  this.mapNotNull { entry ->
    entry.value?.let { value ->
      entry.key to value
    }
  }.toMap()

@Composable
private fun UsePreBuiltPsbts(
  props: TransferConfirmationUiProps,
  selectedPriority: EstimatedTransactionPriority,
  onSuccess: (Map<EstimatedTransactionPriority, Psbt>) -> Unit,
): ScreenModel {
  val preBuiltPsbts = props.preBuiltPsbts
    ?: error("Pre-built PSBTs must be provided when calling this function")

  // Pre-built PSBTs are already app-signed, so we can use them directly
  val appSignedPsbts = EstimatedTransactionPriority.entries.mapNotNull { priority ->
    preBuiltPsbts[priority]?.let { psbt ->
      priority to psbt
    }
  }.toMap()

  // Only continue if we have a PSBT for the selected priority
  SideEffect {
    if (appSignedPsbts.containsKey(selectedPriority)) {
      onSuccess(appSignedPsbts)
    }
  }

  return LoadingBodyModel(
    title = "Loading transaction...",
    onBack = props.onBack,
    id = SendEventTrackerScreenId.SEND_CREATING_PSBT_LOADING,
    eventTrackerShouldTrack = false
  ).asModalFullScreen()
}

@Composable
private fun CreatingAppSignedPsbt(
  bitcoinWalletService: BitcoinWalletService,
  props: TransferConfirmationUiProps,
  selectedPriority: EstimatedTransactionPriority,
  onAppSignSuccess: (
    Map<EstimatedTransactionPriority, Psbt>,
  ) -> Unit,
  onAppSignError: (Throwable) -> Unit,
  onPsbtCreateError: (BdkError) -> Unit,
): ScreenModel {
  val currentOnAppSignSuccess by rememberUpdatedState(onAppSignSuccess)
  val currentOnAppSignError by rememberUpdatedState(onAppSignError)
  val currentOnPsbtCreateError by rememberUpdatedState(onPsbtCreateError)
  LaunchedEffect("create-app-signed-psbt") {
    // The customer can confirm one option and then another, such as after a lost Mobile Pay
    // response that F8e still published. BDK's default coin selection isn't deterministic, so
    // separately built options could spend disjoint coins and both confirm. Build the slowest
    // option first and make the faster exact-amount ones spend its inputs, so every option built
    // here spends a shared input and two of them can't both confirm. This holds only for options
    // built in this pass: this state machine keeps them in [appSignedPsbts] and never builds a
    // second set, but a new instance, such as after leaving and re-entering the send flow, does.
    var sharedInputs: Set<BdkTxIn>? = null
    val psbts =
      props.fees.entries.sortedByDescending { it.key }.associate { entry ->
        val constructionMethod = SpendingWallet.PsbtConstructionMethod.Regular(
          recipientAddress = props.recipientAddress,
          amount = props.sendAmount,
          feePolicy = FeePolicy.Absolute(entry.value),
          coinSelectionStrategy = props.coinSelectionStrategy(sharedInputs)
        )
        val psbtResult =
          createAppSignedPsbt(
            bitcoinWalletService = bitcoinWalletService,
            constructionMethod = constructionMethod
          )
        if (sharedInputs == null) {
          sharedInputs = psbtResult.get()?.inputs
        }

        // If we can't build or sign the psbt for the selected fee, we will invoke the error handlers
        if (entry.key == selectedPriority && psbtResult.isErr) {
          when (val error = psbtResult.error) {
            is BdkError -> currentOnPsbtCreateError(error)
            else -> currentOnAppSignError(error)
          }
        }

        entry.key to psbtResult.get()
      }.filterNotNull()
        .toImmutableMap()

    // only continue if we are able to select the psbt of the original selected fee
    psbts[selectedPriority]?.let { currentOnAppSignSuccess(psbts) }
  }

  return LoadingBodyModel(
    title = "Loading transaction...",
    onBack = props.onBack,
    id = SendEventTrackerScreenId.SEND_CREATING_PSBT_LOADING,
    eventTrackerShouldTrack = false
  ).asModalFullScreen()
}

private suspend fun createAppSignedPsbt(
  bitcoinWalletService: BitcoinWalletService,
  constructionMethod: SpendingWallet.PsbtConstructionMethod,
): Result<Psbt, Throwable> =
  coroutineBinding {
    val wallet = bitcoinWalletService.spendingWallet().value
    ensureNotNull(wallet) { Error("No spending wallet found.") }

    wallet
      .createSignedPsbt(constructionType = constructionMethod)
      .bind()
  }

/**
 * Spends exactly the customer's selected UTXOs. Without a selection, an exact-amount option spends
 * [sharedInputs], the inputs of the first option built, and BDK adds more if the fee needs them.
 * Before any option is built, it spends the coins the coin step showed, or BDK chooses when there
 * are none. A send-all drains the wallet, so its options always share inputs.
 */
private fun TransferConfirmationUiProps.coinSelectionStrategy(
  sharedInputs: Set<BdkTxIn>?,
): CoinSelectionStrategy =
  when {
    selectedOutPoints.isNotEmpty() -> CoinSelectionStrategy.ManuallySelected(selectedOutPoints)
    sendAmount is ExactAmount && sharedInputs != null ->
      CoinSelectionStrategy.Preselected(sharedInputs)
    automaticInputs.isNotEmpty() -> CoinSelectionStrategy.Preselected(automaticInputs)
    else -> CoinSelectionStrategy.Default
  }

/** Whether the transaction spends coins chosen before confirmation, by hand or by the coin step. */
private val TransferConfirmationUiProps.spendsGivenCoins: Boolean
  get() = selectedOutPoints.isNotEmpty() || automaticInputs.isNotEmpty()

/**
 * Returns the PSBT construction failure to keep in UI state, whose error screen uploads its
 * message. When the transaction spends given coins, the message can name their outpoints or
 * amounts, so the returned error names only the type.
 */
private fun TransferConfirmationUiProps.reportablePsbtCreateError(error: BdkError): Throwable =
  if (spendsGivenCoins) {
    Error("Unable to create PSBT (error_type=${error::class.simpleName ?: "Unknown"})")
  } else {
    error
  }

/**
 * Logs a PSBT construction failure. When the transaction spends given coins, the error's message
 * or cause can name their outpoints, such as an unknown UTXO after a sync, so only its type is
 * logged.
 */
private fun TransferConfirmationUiProps.logPsbtCreateError(error: Throwable) {
  if (!spendsGivenCoins) {
    logError(throwable = error) { "Unable to create PSBT: $error" }
  } else {
    val errorType = error::class.simpleName ?: "Unknown"
    val manualSelection = selectedOutPoints.isNotEmpty()
    logError {
      "Unable to create PSBT (error_type=$errorType, manual_selection=$manualSelection)"
    }
  }
}

/**
 * Returns the amount the fee sheet checks each speed against. A send-all PSBT has no change, so it
 * spends its amount plus its fee, and the sheet checks against the amount at the highest fee it
 * can fund.
 */
private fun feeSheetBaseAmount(
  props: TransferConfirmationUiProps,
  psbt: Psbt,
): BitcoinMoney {
  val psbtAmount = BitcoinMoney.sats(psbt.amountSats.toBigInteger())
  return when (props.sendAmount) {
    is ExactAmount -> psbtAmount
    SendAll -> sendAllBaseAmount(psbtAmount + psbt.fee.amount, props.fees)
  }
}

/**
 * The fee sheet needs a PSBT for every option it lists. Without a selection, that's every
 * priority. A manual selection may fund only the slower priorities, which are then the only fee
 * options, so the sheet opens when every one of them was built.
 */
private fun canChangeArrivalTime(
  props: TransferConfirmationUiProps,
  appSignedPsbts: Map<EstimatedTransactionPriority, Psbt>,
): Boolean =
  if (props.selectedOutPoints.isEmpty()) {
    appSignedPsbts.size == EstimatedTransactionPriority.entries.size
  } else {
    appSignedPsbts.size > 1 && appSignedPsbts.keys.containsAll(props.fees.keys)
  }
