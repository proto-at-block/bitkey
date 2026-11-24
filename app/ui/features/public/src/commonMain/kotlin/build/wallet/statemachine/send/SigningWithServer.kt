package build.wallet.statemachine.send

import androidx.compose.runtime.*
import bitkey.verification.TxVerificationApproval
import build.wallet.analytics.events.screen.id.SendEventTrackerScreenId
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.changecommitment.*
import build.wallet.limit.MobilePayService
import build.wallet.logging.logDebug
import build.wallet.statemachine.changecommitment.ChangeCommitmentAuthorizationUiProps
import build.wallet.statemachine.changecommitment.ChangeCommitmentAuthorizationUiStateMachine
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.CompletableDeferred

@Composable
internal fun SigningWithServer(
  psbt: Psbt,
  grant: TxVerificationApproval?,
  mobilePayService: MobilePayService,
  authorizationUiStateMachine: ChangeCommitmentAuthorizationUiStateMachine,
  onSignSuccess: (Psbt) -> Unit,
  onSignError: (Error) -> Unit,
  onCancel: () -> Unit,
): ScreenModel {
  var authorization by remember { mutableStateOf<PendingChangeAuthorization?>(null) }
  val currentOnSignSuccess by rememberUpdatedState(onSignSuccess)
  val currentOnSignError by rememberUpdatedState(onSignError)
  LaunchedEffect("signing-with-server") {
    mobilePayService
      .signPsbtWithMobilePay(
        psbt = psbt,
        grant = grant,
        authorizeChangeCommitment = { request ->
          val response =
            CompletableDeferred<
              Result<ChangeCommitmentAuthorization, ChangeCommitmentRegistrationError>
              >()
          authorization = PendingChangeAuthorization(request, response)
          try {
            response.await()
          } finally {
            response.cancel()
            authorization = null
          }
        }
      )
      .onSuccess { appAndServerSignedPsbt ->
        logDebug { "Successfully signed psbt with server: $appAndServerSignedPsbt" }
        currentOnSignSuccess(appAndServerSignedPsbt)
      }
      .onFailure {
        currentOnSignError(it)
      }
  }
  // Keep the signing effect in composition while NFC is visible. Exiting cancels the entire
  // operation; resuming only changes proof metadata on this same PSBT and verification grant.
  return authorization?.let { pending ->
    authorizationUiStateMachine.model(
      ChangeCommitmentAuthorizationUiProps(pending.request) { pending.response.complete(it) }
    )
  } ?: LoadingBodyModel(
    title = "Initiating transfer...",
    onBack = onCancel,
    id = SendEventTrackerScreenId.SEND_SIGNING_AND_BROADCASTING_LOADING,
    eventTrackerShouldTrack = false
  ).asModalScreen()
}

private class PendingChangeAuthorization(
  val request: ChangeCommitmentAuthorizationRequest,
  val response:
    CompletableDeferred<Result<ChangeCommitmentAuthorization, ChangeCommitmentRegistrationError>>,
)
