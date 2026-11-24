package build.wallet.statemachine.changecommitment

import bitkey.auth.AccessToken
import build.wallet.bitkey.keybox.PrivateAccountMock
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.changecommitment.*
import build.wallet.coroutines.turbine.turbines
import build.wallet.nfc.TransactionFn
import build.wallet.nfc.platform.HardwareInteraction
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.nfc.NfcConfirmableSessionUIStateMachineProps
import build.wallet.statemachine.nfc.NfcConfirmableSessionUiStateMachine
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilBodyMock
import com.github.michaelbull.result.Err
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class ChangeCommitmentEnrollmentUiStateMachineTests : FunSpec({
  val service = ChangeCommitmentEnrollmentServiceFake()
  val complete = turbines.create<Unit>("enrollment complete")
  val cancel = turbines.create<Unit>("enrollment cancel")
  val account = PrivateAccountMock
  val request = ChangeCommitmentAuthorizationRequest(
    registration = ChangeCommitmentRegistrationRequest(
      accountId = account.accountId,
      f8eEnvironment = account.config.f8eEnvironment,
      appAuthKey = account.keybox.activeAppKeyBundle.authKey,
      hardwareAuthKey = account.keybox.activeHwKeyBundle.authKey,
      hardwareType = account.config.hardwareType,
      spendingKeyset = account.keybox.activeSpendingKeyset,
      window = ChangeCommitmentWindow(0, 8, 1)
    ),
    accessToken = AccessToken("test-token"),
    nonce = "test-nonce",
    tokenBinding = "test-binding"
  )
  val ui = ChangeCommitmentEnrollmentUiStateMachineImpl(
    enrollmentService = service,
    authorizationUiStateMachine = ChangeCommitmentAuthorizationUiStateMachineImpl(
      authorizationTransaction = object : ChangeCommitmentAuthorizationTransactionProvider {
      override fun invoke(
        request: ChangeCommitmentAuthorizationRequest,
      ): TransactionFn<HardwareInteraction<ChangeCommitmentAuthorization>> =
        { _, _ -> error("NFC is driven by its presentation fake") }
    },
    nfcUiStateMachine = object : NfcConfirmableSessionUiStateMachine,
      ScreenStateMachineMock<NfcConfirmableSessionUIStateMachineProps<*>>("enrollment-nfc") {}
    )
  )
  val props = ChangeCommitmentEnrollmentUiProps(
    onComplete = { complete.add(Unit) },
    onCancel = { cancel.add(Unit) }
  )

  beforeTest { service.reset() }

  test("verified same keyset restoration completes without an NFC prompt") {
    ui.test(props) {
      complete.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
    service.calls shouldBe 1
  }

  test("explain authorization before hardware and finish only after NFC returns") {
    service.authorizationRequest = request
    ui.test(props) {
      awaitUntilBody<SecureMobilePayBodyModel> { onContinue() }
      val nfcProps =
        awaitUntilBodyMock<NfcConfirmableSessionUIStateMachineProps<ChangeCommitmentAuthorization>> {
        }
      nfcProps.screenPresentationStyle shouldBe props.presentationStyle
      nfcProps.onSuccess(ChangeCommitmentAuthorization(request, "signature"))
      complete.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("canceling the hardware prompt exits without completing enrollment") {
    service.authorizationRequest = request
    ui.test(props) {
      awaitUntilBody<SecureMobilePayBodyModel> { onContinue() }
      awaitBodyMock<NfcConfirmableSessionUIStateMachineProps<ChangeCommitmentAuthorization>> {
        onCancel()
      }
      cancel.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  listOf(
    ChangeCommitmentRegistrationError.Mismatch to "Unable to verify your wallet",
    ChangeCommitmentRegistrationError.UpgradeRequired to "Update your Bitkey",
    ChangeCommitmentRegistrationError.AuthorizationExpired to "Confirmation expired"
  ).forEach { (error, title) ->
    test("typed $error has an actionable error screen") {
      service.result = Err(error)
      ui.test(props) {
        awaitUntilBody<FormBodyModel> { header.shouldNotBeNull().headline shouldBe title }
      }
    }
  }
})
