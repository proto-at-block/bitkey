package build.wallet.statemachine.changecommitment

import androidx.compose.runtime.*
import build.wallet.analytics.events.screen.context.NfcEventTrackerScreenIdContext
import build.wallet.changecommitment.*
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.statemachine.core.*
import build.wallet.statemachine.limit.MobilePayAppSegment
import build.wallet.statemachine.nfc.NfcConfirmableSessionUIStateMachineProps
import build.wallet.statemachine.nfc.NfcConfirmableSessionUiStateMachine
import build.wallet.statemachine.send.hardwareconfirmation.HardwareConfirmationContent
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

interface ChangeCommitmentAuthorizationUiStateMachine :
  StateMachine<ChangeCommitmentAuthorizationUiProps, ScreenModel>

data class ChangeCommitmentAuthorizationUiProps(
  val request: ChangeCommitmentAuthorizationRequest,
  val presentationStyle: ScreenPresentationStyle = ScreenPresentationStyle.Modal,
  val onResult: (Result<ChangeCommitmentAuthorization, ChangeCommitmentRegistrationError>) -> Unit,
)

/** An explicit continue step precedes NFC; this never approves or retries a registration itself. */
@BitkeyInject(ActivityScope::class)
class ChangeCommitmentAuthorizationUiStateMachineImpl(
  private val authorizationTransaction: ChangeCommitmentAuthorizationTransactionProvider,
  private val nfcUiStateMachine: NfcConfirmableSessionUiStateMachine,
) : ChangeCommitmentAuthorizationUiStateMachine {
  @Composable
  override fun model(props: ChangeCommitmentAuthorizationUiProps): ScreenModel {
    var continued by remember(props.request) { mutableStateOf(false) }
    if (!continued) return SecureMobilePayBodyModel(
      onContinue = { continued = true },
      onBack = { props.onResult(Err(ChangeCommitmentRegistrationError.Cancelled)) }
    ).asModalScreen().copy(presentationStyle = props.presentationStyle)
    return nfcUiStateMachine.model(
      NfcConfirmableSessionUIStateMachineProps(
        session = authorizationTransaction(props.request),
        onSuccess = { props.onResult(Ok(it)) },
        onCancel = { props.onResult(Err(ChangeCommitmentRegistrationError.Cancelled)) },
        onError = {
          props.onResult(Err(it.asChangeCommitmentRegistrationError()))
          true
        },
        segment = MobilePayAppSegment,
        actionDescription = "Securing Mobile Pay change addresses",
        screenPresentationStyle = props.presentationStyle,
        eventTrackerContext = NfcEventTrackerScreenIdContext.SIGN_ACTION_PROOF,
        shouldShowLongRunningOperation = true,
        confirmationContent = HardwareConfirmationContent(
          title = "Secure Mobile Pay",
          body = "Confirm on your Bitkey to authorize your wallet’s change addresses " +
            "for Mobile Pay, then continue.",
          confirmButtonText = "Continue",
          cancelButtonText = "Cancel",
          canceledTitle = "Mobile Pay setup canceled",
          canceledBody = "Make sure you’ve also canceled on your Bitkey."
        )
      )
    )
  }
}
