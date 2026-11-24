package build.wallet.statemachine.changecommitment

import bitkey.auth.AccessToken
import build.wallet.bitkey.keybox.PrivateAccountMock
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.changecommitment.*
import build.wallet.coroutines.turbine.turbines
import build.wallet.nfc.TransactionFn
import build.wallet.nfc.platform.HardwareInteraction
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.core.test
import build.wallet.statemachine.nfc.NfcConfirmableSessionUIStateMachineProps
import build.wallet.statemachine.nfc.NfcConfirmableSessionUiStateMachine
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ChangeCommitmentAuthorizationUiStateMachineTests : FunSpec({
  val results =
    turbines.create<Result<ChangeCommitmentAuthorization, ChangeCommitmentRegistrationError>>(
      "authorization result"
    )
  val account = PrivateAccountMock
  val request = ChangeCommitmentAuthorizationRequest(
    ChangeCommitmentRegistrationRequest(account.accountId, account.config.f8eEnvironment,
      account.keybox.activeAppKeyBundle.authKey, account.config.hardwareType,
      account.keybox.activeSpendingKeyset, ChangeCommitmentWindow(4, 12, 1),
      account.keybox.activeHwKeyBundle.authKey
    ),
    AccessToken("token"), "nonce", "binding"
  )
  val ui = ChangeCommitmentAuthorizationUiStateMachineImpl(
    object : ChangeCommitmentAuthorizationTransactionProvider {
      override fun invoke(
        request: ChangeCommitmentAuthorizationRequest,
      ): TransactionFn<HardwareInteraction<ChangeCommitmentAuthorization>> =
        { _, _ -> error("NFC is driven by its presentation fake") }
    },
    object : NfcConfirmableSessionUiStateMachine,
      ScreenStateMachineMock<NfcConfirmableSessionUIStateMachineProps<*>>("renewal-nfc") {}
  )
  val props = ChangeCommitmentAuthorizationUiProps(request, onResult = results::add)
  test("requires an explicit continue before beginning hardware authorization") {
    ui.test(props) {
      awaitBody<SecureMobilePayBodyModel> { onContinue() }
      awaitBodyMock<NfcConfirmableSessionUIStateMachineProps<ChangeCommitmentAuthorization>> {
        screenPresentationStyle shouldBe props.presentationStyle
        val approved = ChangeCommitmentAuthorization(request, "signature")
        onSuccess(approved)
        results.awaitItem() shouldBe Ok(approved)
      }
    }
  }
  test("canceling explanation does not open NFC") {
    ui.test(props) {
      awaitBody<SecureMobilePayBodyModel> { onBack() }
      results.awaitItem() shouldBe Err(ChangeCommitmentRegistrationError.Cancelled)
    }
  }
  test("canceling NFC returns cancellation without authorizing a second attempt") {
    ui.test(props) {
      awaitBody<SecureMobilePayBodyModel> { onContinue() }
      awaitBodyMock<NfcConfirmableSessionUIStateMachineProps<ChangeCommitmentAuthorization>> {
        onCancel()
      }
      results.awaitItem() shouldBe Err(ChangeCommitmentRegistrationError.Cancelled)
    }
  }
})
