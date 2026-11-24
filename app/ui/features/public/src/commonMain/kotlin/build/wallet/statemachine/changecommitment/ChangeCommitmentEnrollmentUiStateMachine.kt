package build.wallet.statemachine.changecommitment

import androidx.compose.runtime.*
import build.wallet.analytics.events.screen.id.MobilePayEventTrackerScreenId
import build.wallet.changecommitment.*
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.statemachine.core.*
import build.wallet.statemachine.limit.MobilePayAppSegment
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.CompletableDeferred

interface ChangeCommitmentEnrollmentUiStateMachine :
  StateMachine<ChangeCommitmentEnrollmentUiProps, ScreenModel>

data class ChangeCommitmentEnrollmentUiProps(
  val onComplete: () -> Unit,
  val onCancel: () -> Unit,
  val presentationStyle: ScreenPresentationStyle = ScreenPresentationStyle.Root,
)

/** Uses the existing W1 single-tap / W3 confirmed two-tap presentation. */
@BitkeyInject(ActivityScope::class)
class ChangeCommitmentEnrollmentUiStateMachineImpl(
  private val enrollmentService: ChangeCommitmentEnrollmentService,
  private val authorizationUiStateMachine: ChangeCommitmentAuthorizationUiStateMachine,
) : ChangeCommitmentEnrollmentUiStateMachine {
  @Composable
  override fun model(props: ChangeCommitmentEnrollmentUiProps): ScreenModel {
    var attempt by remember { mutableIntStateOf(0) }
    var state: State by remember { mutableStateOf(State.Working) }
    var progress by remember { mutableStateOf(ChangeCommitmentRegistrationProgress.RefreshingMetadata) }
    val currentProps by rememberUpdatedState(props)
    // This effect survives the NFC state transition. Leaving this screen cancels the
    // entire operation, including a suspended authorization, rather than orphaning it.
    LaunchedEffect(attempt) {
      state = State.Working
      enrollmentService.enroll(
        authorize = { request ->
          val response =
            CompletableDeferred<Result<ChangeCommitmentAuthorization, ChangeCommitmentRegistrationError>>()
          state = State.Authorizing(request, response)
          try {
            response.await().also { state = State.Working }
          } finally {
            response.cancel()
          }
        },
        onProgress = { progress = it }
      ).onSuccess { currentProps.onComplete() }
        .onFailure {
          if (it == ChangeCommitmentRegistrationError.Cancelled) currentProps.onCancel()
          else state = State.Failed(it)
        }
    }
    val body = when (val current = state) {
      State.Working -> LoadingBodyModel(
        id = MobilePayEventTrackerScreenId.MOBILE_PAY_ENROLLMENT_LOADING,
        title = when (progress) {
          ChangeCommitmentRegistrationProgress.ComputingRoot -> "Preparing Mobile Pay…"
          ChangeCommitmentRegistrationProgress.AwaitingHardware -> "Preparing your Bitkey…"
          ChangeCommitmentRegistrationProgress.VerifyingHardware -> "Verifying your Bitkey…"
          ChangeCommitmentRegistrationProgress.Registering -> "Securing Mobile Pay…"
          ChangeCommitmentRegistrationProgress.RefreshingMetadata -> "Checking Mobile Pay…"
        },
        onBack = props.onCancel
      ).asRootScreen()
      is State.Authorizing -> authorizationUiStateMachine.model(
        ChangeCommitmentAuthorizationUiProps(
          request = current.request,
          presentationStyle = props.presentationStyle,
          onResult = { current.response.complete(it) }
        )
      )
      is State.Failed -> ErrorFormBodyModel(
        title = when (current.error) {
          ChangeCommitmentRegistrationError.UpgradeRequired -> "Update your Bitkey"
          ChangeCommitmentRegistrationError.Mismatch -> "Unable to verify your wallet"
          ChangeCommitmentRegistrationError.AuthorizationExpired -> "Confirmation expired"
          else -> "Unable to finish Mobile Pay setup"
        },
        subline = when (current.error) {
          ChangeCommitmentRegistrationError.UpgradeRequired -> "Update your Bitkey firmware before trying again."
          ChangeCommitmentRegistrationError.Mismatch -> "Your wallet and Bitkey did not match. Reconnect your Bitkey and try again."
          ChangeCommitmentRegistrationError.AuthorizationExpired -> "Try again to confirm with your Bitkey."
          ChangeCommitmentEnrollmentError.ConfigurationUnavailable -> "Mobile Pay setup is not available yet. Please try again later."
          else -> "Your spending limit has not been changed. Please try again."
        },
        primaryButton = ButtonDataModel("Try again", onClick = { attempt++ }),
        secondaryButton = ButtonDataModel("Cancel", onClick = props.onCancel),
        eventTrackerScreenId = MobilePayEventTrackerScreenId.MOBILE_PAY_ENROLLMENT_FAILURE,
        errorData = ErrorData(MobilePayAppSegment, "Enrolling Mobile Pay change addresses", current.error)
      ).asRootScreen()
    }
    return body.copy(presentationStyle = props.presentationStyle)
  }

  private sealed interface State {
    data object Working : State
    data class Authorizing(
      val request: ChangeCommitmentAuthorizationRequest,
      val response: CompletableDeferred<Result<ChangeCommitmentAuthorization, ChangeCommitmentRegistrationError>>,
    ) : State
    data class Failed(val error: Error) : State
  }
}
