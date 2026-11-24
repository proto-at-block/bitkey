package build.wallet.statemachine.limit

import androidx.compose.runtime.*
import build.wallet.analytics.events.screen.id.MobilePayEventTrackerScreenId
import build.wallet.changecommitment.ChangeCommitmentEnrollmentError
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.feature.flags.ChangeCommitmentEnrollmentFeatureFlag
import build.wallet.limit.MobilePayService
import build.wallet.limit.SpendingLimit
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.money.formatter.MoneyDisplayFormatter
import build.wallet.platform.settings.Locale
import build.wallet.statemachine.changecommitment.ChangeCommitmentEnrollmentUiProps
import build.wallet.statemachine.changecommitment.ChangeCommitmentEnrollmentUiStateMachine
import build.wallet.statemachine.core.*
import build.wallet.statemachine.core.RetreatStyle.Close
import build.wallet.statemachine.limit.SpendingLimitUiState.*
import build.wallet.statemachine.limit.picker.SpendingLimitPickerUiProps
import build.wallet.statemachine.limit.picker.SpendingLimitPickerUiStateMachine
import build.wallet.time.TimeZoneProvider
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess

@BitkeyInject(ActivityScope::class)
class SetSpendingLimitUiStateMachineImpl(
  private val changeCommitmentEnrollmentFeatureFlag: ChangeCommitmentEnrollmentFeatureFlag,
  private val changeCommitmentEnrollmentUiStateMachine: ChangeCommitmentEnrollmentUiStateMachine,
  private val spendingLimitPickerUiStateMachine: SpendingLimitPickerUiStateMachine,
  private val timeZoneProvider: TimeZoneProvider,
  private val moneyDisplayFormatter: MoneyDisplayFormatter,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val mobilePayService: MobilePayService,
) : SetSpendingLimitUiStateMachine {
  @Composable
  override fun model(props: SpendingLimitProps): ScreenModel {
    var uiState: SpendingLimitUiState by remember {
      val enrollFirst = changeCommitmentEnrollmentFeatureFlag.flagValue().value.value &&
        props.account.keybox.activeSpendingKeyset.isPrivateWallet
      mutableStateOf(
        if (enrollFirst) {
          EnrollingChangeCommitment
        } else {
          PickingAndConfirmingSpendingLimitUiState(props.currentSpendingLimit)
        }
      )
    }

    return when (val state = uiState) {
      EnrollingChangeCommitment -> changeCommitmentEnrollmentUiStateMachine.model(
        ChangeCommitmentEnrollmentUiProps(
          onComplete = {
            uiState = PickingAndConfirmingSpendingLimitUiState(props.currentSpendingLimit)
          },
          onCancel = props.onClose
        )
      )
      is PickingAndConfirmingSpendingLimitUiState ->
        PickingAndConfirmingSpendingLimitScreenModel(
          props = props,
          state = state,
          onLimitPickedAndConfirmed = { fiatLimit, btcLimit, spendingLimit, proof, locale ->
            uiState =
              SavingLimitUiState(
                selectedFiatLimit = fiatLimit,
                selectedBtcLimit = btcLimit,
                spendingLimit = spendingLimit,
                proof = proof,
                locale = locale
              )
          }
        )

      is ReceivedSavingErrorUiState ->
        FailedToSetLimitScreenModel(
          error = state.error,
          onGoBack = {
            uiState = PickingAndConfirmingSpendingLimitUiState(props.currentSpendingLimit)
          }
        )

      is SavingLimitUiState ->
        SavingLimitScreenModel(
          state = state,
          onResult = { result ->
            result
              .onSuccess {
                uiState =
                  SpendingLimitIsSetUiState(
                    selectedBtcLimit = state.selectedBtcLimit,
                    selectedFiatLimit = state.selectedFiatLimit,
                    spendingLimit = state.spendingLimit
                  )
              }
              .onFailure { error ->
                uiState = if (error == ChangeCommitmentEnrollmentError.EnrollmentRequired) {
                  // Enrollment became required after this flow opened (e.g. the flag turned on).
                  EnrollingChangeCommitment
                } else {
                  ReceivedSavingErrorUiState(error)
                }
              }
          }
        )

      is SpendingLimitIsSetUiState -> SpendingLimitIsSetScreenModel(props, state)
    }
  }

  @Composable
  private fun SavingLimitScreenModel(
    state: SavingLimitUiState,
    onResult: (Result<Unit, Error>) -> Unit,
  ): ScreenModel {
    SaveLimitEffect(state, onResult)

    return LoadingBodyModel(
      id = MobilePayEventTrackerScreenId.MOBILE_PAY_LIMIT_UPDATE_LOADING,
      title = "Saving Limit..."
    ).asModalScreen()
  }

  @Composable
  private fun SaveLimitEffect(
    state: SavingLimitUiState,
    onResult: (Result<Unit, Error>) -> Unit,
  ) {
    LaunchedEffect("saving-spending-limit") {
      mobilePayService
        .setLimit(
          spendingLimit = state.spendingLimit,
          proof = state.proof,
          locale = state.locale
        )
        .apply(onResult)
    }
  }

  @Composable
  private fun PickingAndConfirmingSpendingLimitScreenModel(
    props: SpendingLimitProps,
    state: PickingAndConfirmingSpendingLimitUiState,
    onLimitPickedAndConfirmed: (
      FiatMoney,
      BitcoinMoney,
      SpendingLimit,
      PrivilegedActionProof,
      Locale,
    ) -> Unit,
  ): ScreenModel {
    val fiatCurrency by fiatCurrencyPreferenceRepository.fiatCurrencyPreference.collectAsState()
    return spendingLimitPickerUiStateMachine.model(
      props = SpendingLimitPickerUiProps(
        account = props.account,
        initialLimit = state.selectedFiatLimit ?: FiatMoney.zero(fiatCurrency),
        retreat = Retreat(
          style = Close,
          onRetreat = props.onClose
        ),
        onSaveLimit = { fiatLimit, btcLimit, proof, locale ->
          val spendingLimit = SpendingLimit(
            active = true,
            amount = fiatLimit,
            timezone = timeZoneProvider.current()
          )
          onLimitPickedAndConfirmed(fiatLimit, btcLimit, spendingLimit, proof, locale)
        }
      )
    )
  }

  @Composable
  private fun SpendingLimitIsSetScreenModel(
    props: SpendingLimitProps,
    state: SpendingLimitIsSetUiState,
  ): ScreenModel {
    val fiatString = moneyDisplayFormatter.format(state.selectedFiatLimit)
    val btcString = moneyDisplayFormatter.format(state.selectedBtcLimit)
    return SuccessBodyModel(
      id = MobilePayEventTrackerScreenId.MOBILE_PAY_LIMIT_UPDATE_SUCCESS,
      title = "You're all set",
      message =
        "Now you can spend up to $fiatString " +
          "($btcString) per day with just your phone.",
      primaryButtonModel = ButtonDataModel(
        text = "Done",
        onClick = { props.onSetLimit(state.spendingLimit) }
      )
    ).asModalScreen()
  }

  @Composable
  private fun FailedToSetLimitScreenModel(
    error: Error,
    onGoBack: () -> Unit,
  ) =
    ErrorFormBodyModel(
      title = "We were unable to set your spending limit.",
      subline = "Make sure you are connected to the internet or try again later.",
      primaryButton = ButtonDataModel(text = "Go Back", onClick = onGoBack),
      errorData = ErrorData(
        segment = MobilePayAppSegment,
        actionDescription = "Saving mobile pay spending limit",
        cause = error
      ),
      eventTrackerScreenId = MobilePayEventTrackerScreenId.MOBILE_PAY_LIMIT_UPDATE_FAILURE
    ).asModalScreen()
}

sealed interface SpendingLimitUiState {
  data object EnrollingChangeCommitment : SpendingLimitUiState

  /**
   * Displays the spending limit picker UI allowing the user to select the limit amount.
   * In this step the user also confirms the limit with hardware.
   */
  data class PickingAndConfirmingSpendingLimitUiState(
    val selectedFiatLimit: FiatMoney?,
  ) : SpendingLimitUiState

  /**
   * Saving limit, shows a loading screen
   *
   * @property selectedBtcLimit The limit the user would like to update to in btc
   * @property selectedFiatLimit The limit the user would like to update to in fiat
   * @property spendingLimit - The initialized spending limit
   * @property proof - The proof received from hardware authorization to verify the action
   */
  data class SavingLimitUiState(
    val selectedBtcLimit: BitcoinMoney,
    val selectedFiatLimit: FiatMoney,
    val spendingLimit: SpendingLimit,
    val proof: PrivilegedActionProof,
    val locale: Locale,
  ) : SpendingLimitUiState

  /**
   * Displays once the spending limit is successfully saved
   *
   * @property selectedBtcLimit The limit the user would like to update to in btc
   * @property selectedFiatLimit The limit the user would like to update to in fiat
   */
  data class SpendingLimitIsSetUiState(
    val selectedBtcLimit: BitcoinMoney,
    val selectedFiatLimit: FiatMoney,
    val spendingLimit: SpendingLimit,
  ) : SpendingLimitUiState

  /**
   * Received saving error while saving to the backend
   */
  data class ReceivedSavingErrorUiState(val error: Error) : SpendingLimitUiState
}
