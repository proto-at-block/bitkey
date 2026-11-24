package build.wallet.statemachine.send

import app.cash.turbine.Turbine
import app.cash.turbine.test
import bitkey.auth.AccessToken
import bitkey.verification.FakeTxVerificationApproval
import bitkey.verification.TxVerificationApproval
import bitkey.verification.TxVerificationServiceFake
import build.wallet.analytics.events.screen.id.TxVerificationEventTrackerScreenId
import build.wallet.bdk.bindings.BdkError
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.TransactionPriorityPreferenceFake
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.PrivateAccountMock
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.changecommitment.*
import build.wallet.coroutines.flow.ConfirmationState
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.f8e.mobilepay.MobilePayChangeCommitmentError
import build.wallet.feature.flags.TxVerificationFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.ktor.result.HttpError.NetworkError
import build.wallet.limit.DailySpendingLimitStatus
import build.wallet.limit.MobilePayDisabledDataMock
import build.wallet.limit.MobilePayEnabledDataMock
import build.wallet.limit.MobilePayServiceMock
import build.wallet.statemachine.changecommitment.ChangeCommitmentAuthorizationUiProps
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcSessionUiProps
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilBodyMock
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.statemachine.ui.robots.click
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf

fun FunSpec.transferConfirmationUiStateMachineTests(
  props: TransferConfirmationUiProps,
  onTransferInitiatedCalls: Turbine<Psbt>,
  onBackCalls: Turbine<Unit>,
  onExitCalls: Turbine<Unit>,
  spendingWallet: SpendingWalletMock,
  bitcoinWalletService: BitcoinWalletServiceFake,
  transactionPriorityPreference: TransactionPriorityPreferenceFake,
  mobilePayService: MobilePayServiceMock,
  appSignedPsbt: Psbt,
  appAndHwSignedPsbt: Psbt,
  stateMachine: TransferConfirmationUiStateMachineImpl,
  signTransactionNfcSessionUIStateMachineId: String,
  txVerificationServiceFake: TxVerificationServiceFake,
  verificationFlag: TxVerificationFeatureFlag,
) {
  fun authorizationRequest(): ChangeCommitmentAuthorizationRequest {
    val account = PrivateAccountMock
    return ChangeCommitmentAuthorizationRequest(
      ChangeCommitmentRegistrationRequest(
        account.accountId, account.config.f8eEnvironment, account.keybox.activeAppKeyBundle.authKey,
        account.config.hardwareType, account.keybox.activeSpendingKeyset,
        ChangeCommitmentWindow(4, 12, 1),
        account.keybox.activeHwKeyBundle.authKey
      ), AccessToken("test-token"), "nonce", "binding"
    )
  }

  test("renewal approval resumes the same app-signed transaction and verification grant") {
    verificationFlag.setFlagValue(true)
    txVerificationServiceFake.requireVerification = false
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    val request = authorizationRequest()
    mobilePayService.authorizationRequest = request
    stateMachine.test(props) {
      awaitUntilBody<TransferConfirmationScreenModel> { clickPrimaryButton() }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
      awaitUntilBodyMock<ChangeCommitmentAuthorizationUiProps> {
        this.request shouldBe request
        onResult(Ok(ChangeCommitmentAuthorization(request, "approved")))
      }
      mobilePayService.signPsbtGrants.awaitItem() shouldBe FakeTxVerificationApproval
      val signed = mobilePayService.signPsbtCalls.awaitItem() as Psbt
      signed.id shouldBe appSignedPsbt.id
      signed.base64.startsWith(appSignedPsbt.base64) shouldBe true
      onTransferInitiatedCalls.awaitItem() shouldBe signed
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("back during server signing cancels the call and retains the same PSBT and grant") {
    verificationFlag.setFlagValue(true)
    txVerificationServiceFake.requireVerification = false
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    val entered = CompletableDeferred<Unit>()
    val canceled = CompletableDeferred<Unit>()
    val attempts = mutableListOf<Pair<Psbt, TxVerificationApproval?>>()
    mobilePayService.onSign = { psbt, grant ->
      attempts += psbt to grant
      if (attempts.size == 1) {
        entered.complete(Unit)
        try {
          awaitCancellation()
        } finally {
          canceled.complete(Unit)
        }
      }
    }
    stateMachine.test(props) {
      awaitUntilBody<TransferConfirmationScreenModel> { clickPrimaryButton() }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
      entered.await()
      awaitUntilBody<LoadingSuccessBodyModel> { onBack.shouldNotBeNull().invoke() }
      val confirmation = awaitUntilBody<TransferConfirmationScreenModel> {}
      canceled.await()
      bitcoinWalletService.broadcastedPsbts.value shouldBe emptyList()
      // A rebuild would now fail, so a second successful send must reuse the prior PSBT.
      spendingWallet.createSignedPsbtResult = Err(BdkError.InsufficientFunds(Exception(""), null))
      confirmation.clickPrimaryButton()
      mobilePayService.signPsbtCalls.awaitItem()
      mobilePayService.signPsbtGrants.awaitItem() shouldBe FakeTxVerificationApproval
      onTransferInitiatedCalls.awaitItem()
      attempts shouldBe listOf(
        appSignedPsbt to FakeTxVerificationApproval,
        appSignedPsbt to FakeTxVerificationApproval
      )
      cancelAndIgnoreRemainingEvents()
    }
  }

  listOf(
    ChangeCommitmentRegistrationError.Busy,
    ChangeCommitmentRegistrationError.HardwareFailure(Error("NFC failed"))
  ).forEach { failure ->
    test("authorization $failure offers hardware signing of the original transaction") {
      verificationFlag.setFlagValue(true)
      txVerificationServiceFake.requireVerification = false
      spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
      mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable
      mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
      mobilePayService.authorizationRequest = authorizationRequest()
      val grants = mutableListOf<TxVerificationApproval?>()
      mobilePayService.onSign = { _, grant -> grants += grant }
      stateMachine.test(props) {
        awaitUntilBody<TransferConfirmationScreenModel> { clickPrimaryButton() }
        mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
        awaitUntilBodyMock<ChangeCommitmentAuthorizationUiProps> { onResult(Err(failure)) }
        awaitUntilBody<FormBodyModel> {
          header.shouldNotBeNull().headline shouldBe
            "We couldn’t send this as a mobile-only transaction"
          clickPrimaryButton()
        }
        awaitUntilBodyMock<SignTransactionNfcSessionUiProps> {
          psbt shouldBe appSignedPsbt
          onSuccess(appAndHwSignedPsbt)
        }
        grants shouldBe listOf(FakeTxVerificationApproval)
        onTransferInitiatedCalls.awaitItem() shouldBe appAndHwSignedPsbt
        cancelAndIgnoreRemainingEvents()
      }
    }
  }

  test("account changed during signing exits without a previous-account hardware fallback") {
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.signPsbtWithMobilePayResult = Err(ChangeCommitmentSigningError.AccountChanged)
    stateMachine.test(props) {
      awaitUntilBody<TransferConfirmationScreenModel> { clickPrimaryButton() }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
      awaitUntilBody<FormBodyModel> {
        header.shouldNotBeNull().headline shouldBe "We couldn’t send this transaction"
      }
      mobilePayService.signPsbtCalls.awaitItem()
      mobilePayService.signPsbtGrants.awaitItem()
      bitcoinWalletService.broadcastedPsbts.value shouldBe emptyList()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("server change index limit offers hardware signing of the same transaction") {
    verificationFlag.setFlagValue(true)
    txVerificationServiceFake.requireVerification = false
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.signPsbtWithMobilePayResult =
      Err(MobilePayChangeCommitmentError.IndexLimitExceeded)
    stateMachine.test(props) {
      awaitUntilBody<TransferConfirmationScreenModel> { clickPrimaryButton() }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
      awaitUntilBody<FormBodyModel> {
        header.shouldNotBeNull().headline shouldBe
          "We couldn’t send this as a mobile-only transaction"
        primaryButton.shouldNotBeNull().text shouldBe "Continue"
        clickPrimaryButton()
      }
      mobilePayService.signPsbtCalls.awaitItem()
      mobilePayService.signPsbtGrants.awaitItem() shouldBe FakeTxVerificationApproval
      awaitUntilBodyMock<SignTransactionNfcSessionUiProps> {
        psbt shouldBe appSignedPsbt
        onSuccess(appAndHwSignedPsbt)
      }
      onTransferInitiatedCalls.awaitItem() shouldBe appAndHwSignedPsbt
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("canceled renewal retains confirmation and ignores a late approval callback") {
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    val request = authorizationRequest()
    mobilePayService.authorizationRequest = request
    stateMachine.test(props) {
      awaitUntilBody<TransferConfirmationScreenModel> { clickPrimaryButton() }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
      val authorization = awaitUntilBodyMock<ChangeCommitmentAuthorizationUiProps> {}
      authorization.onResult(Err(ChangeCommitmentRegistrationError.Cancelled))
      awaitUntilBody<TransferConfirmationScreenModel> {}
      authorization.onResult(Ok(ChangeCommitmentAuthorization(request, "late signature")))
      bitcoinWalletService.broadcastedPsbts.value shouldBe emptyList()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("onBack from TransferConfirmationScreenModel invokes props.onBack") {
    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<TransferConfirmationScreenModel> {
        onBack()
      }

      onBackCalls.awaitItem()
    }
  }

  test("create unsigned psbt error - insufficient funds") {
    spendingWallet.createSignedPsbtResult =
      Err(BdkError.InsufficientFunds(Exception(""), null))

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      // Error screen
      awaitBody<FormBodyModel> {
        with(header.shouldNotBeNull()) {
          headline.shouldBe("We couldn’t send this transaction")
          sublineModel.shouldNotBeNull().string.shouldBe(
            "The amount you are trying to send is too high. Please decrease the amount and try again."
          )
        }
        with(primaryButton.shouldNotBeNull()) {
          text.shouldBe("Go Back")
          onClick()
        }
      }
      onBackCalls.awaitItem()
    }
  }

  test("create unsigned psbt error - other error") {
    spendingWallet.createSignedPsbtResult = Err(BdkError.Generic(Exception(""), null))

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        expectGenericErrorMessage()
        clickPrimaryButton()
      }
      onExitCalls.awaitItem()
    }
  }

  test("[app & hw] failure to sign with app key presents error message") {
    spendingWallet.createSignedPsbtResult = Err(BdkError.Generic(Exception(""), null))
    transactionPriorityPreference.preference.shouldBeNull()

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        expectGenericErrorMessage()
        clickPrimaryButton()
      }
      onExitCalls.awaitItem()
    }

    transactionPriorityPreference.preference.shouldBeNull()
  }

  test("[app & hw] successfully signing, but failing to broadcast presents error") {
    val transactionPriority = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    bitcoinWalletService.broadcastError = BdkError.Generic(Exception(""), null)

    stateMachine.test(
      props.copy(
        selectedPriority = transactionPriority
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithHardware
      awaitBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUIStateMachineId
      ) {
        onSuccess(appAndHwSignedPsbt)
      }

      // FinalizingAndBroadcastingTransaction
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      bitcoinWalletService.broadcastedPsbts.test {
        awaitUntil { it.isNotEmpty() }.shouldContainExactly(appAndHwSignedPsbt)
      }

      // ReceivedBdkError
      awaitBody<FormBodyModel> {
        expectGenericErrorMessage()
        clickPrimaryButton()
      }
      onExitCalls.awaitItem()
    }

    transactionPriorityPreference.preference.shouldBeNull()
  }

  test("[app & server] successful signing syncs, broadcasts, calls onTransferInitiated") {
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithServer
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      mobilePayService.signPsbtGrants.awaitItem().shouldBeNull()

      // Signing and broadcasting now have independent loading models so the signing effect
      // can remain in composition while hardware authorization is visible.
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      bitcoinWalletService.broadcastedPsbts.test {
        awaitUntil { it.isNotEmpty() }.shouldContainExactly(mobilePayService.signPsbtCalls.awaitItem())
      }
    }

    transactionPriorityPreference.preference.shouldBe(preferenceToSet)
    onTransferInitiatedCalls.awaitItem()
  }

  test("[App+Server w/Verification] successful signing syncs, broadcasts, calls onTransferInitiated") {
    verificationFlag.setFlagValue(true)
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    txVerificationServiceFake.requireVerification = true

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<VerifyConfirmation> {
        onContinue()
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithServer
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      mobilePayService.signPsbtGrants.awaitItem().shouldBe(FakeTxVerificationApproval)

      // Signing and broadcasting now have independent loading models so the signing effect
      // can remain in composition while hardware authorization is visible.
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      bitcoinWalletService.broadcastedPsbts.test {
        awaitUntil { it.isNotEmpty() }.shouldContainExactly(mobilePayService.signPsbtCalls.awaitItem())
      }
    }

    transactionPriorityPreference.preference.shouldBe(preferenceToSet)
    onTransferInitiatedCalls.awaitItem()
  }
  test("Verification cancels") {
    verificationFlag.setFlagValue(true)
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    txVerificationServiceFake.requireVerification = true
    txVerificationServiceFake.verificationResult = Ok(
      flowOf(ConfirmationState.Pending)
    )

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<VerifyConfirmation> {
        onContinue()
      }

      awaitBody<LoadingSuccessBodyModel> {
        secondaryButton.shouldNotBeNull().click()
      }

      awaitBody<TransactionCanceledBodyModel>(TxVerificationEventTrackerScreenId.VERIFICATION_CANCELED) {
        onExit()
      }
      onBackCalls.awaitItem()
    }
  }

  test("Verification retry returns to VerifyConfirmation") {
    verificationFlag.setFlagValue(true)
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    txVerificationServiceFake.requireVerification = true
    txVerificationServiceFake.verificationResult = Ok(
      flowOf(ConfirmationState.Pending)
    )

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<VerifyConfirmation> {
        onContinue()
      }

      awaitBody<LoadingSuccessBodyModel> {
        primaryButton.shouldNotBeNull().click()
      }

      awaitBody<VerifyConfirmation>()
    }
  }

  test("[App+HW w/Verification] successful signing syncs, broadcasts, calls onTransferInitiated") {
    verificationFlag.setFlagValue(true)
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    txVerificationServiceFake.requireVerification = true

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayDisabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<VerifyConfirmation> {
        onContinue()
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithHardware
      awaitBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUIStateMachineId
      ) {
        onSuccess(appAndHwSignedPsbt)
      }

      // FinalizingAndBroadcastingTransaction
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      bitcoinWalletService.broadcastedPsbts.test {
        awaitUntil { it.isNotEmpty() }.shouldContainExactly(appAndHwSignedPsbt)
      }
    }

    transactionPriorityPreference.preference.shouldBe(preferenceToSet)
    onTransferInitiatedCalls.awaitItem()
  }

  test("[App+Server w/Direct Grant] successful signing syncs, broadcasts, calls onTransferInitiated") {
    verificationFlag.setFlagValue(true)
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    txVerificationServiceFake.requireVerification = false

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      awaitBody<LoadingSuccessBodyModel>()

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithServer
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.signPsbtGrants.awaitItem().shouldBe(FakeTxVerificationApproval)

      // Signing and broadcasting now have independent loading models so the signing effect
      // can remain in composition while hardware authorization is visible.
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      bitcoinWalletService.broadcastedPsbts.test {
        awaitUntil { it.isNotEmpty() }.shouldContainExactly(mobilePayService.signPsbtCalls.awaitItem())
      }
    }

    transactionPriorityPreference.preference.shouldBe(preferenceToSet)
    onTransferInitiatedCalls.awaitItem()
  }

  test("[App+HW w/Direct Grant] successful signing syncs, broadcasts, calls onTransferInitiated") {
    verificationFlag.setFlagValue(true)
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    txVerificationServiceFake.requireVerification = false

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayDisabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      awaitBody<LoadingSuccessBodyModel>()

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithHardware
      awaitBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUIStateMachineId
      ) {
        onSuccess(appAndHwSignedPsbt)
      }

      // FinalizingAndBroadcastingTransaction
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      bitcoinWalletService.broadcastedPsbts.test {
        awaitUntil { it.isNotEmpty() }.shouldContainExactly(appAndHwSignedPsbt)
      }
    }

    transactionPriorityPreference.preference.shouldBe(preferenceToSet)
    onTransferInitiatedCalls.awaitItem()
  }

  test("Verification canceled") {
    verificationFlag.setFlagValue(true)
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    txVerificationServiceFake.requireVerification = true
    txVerificationServiceFake.verificationResult = Ok(
      flowOf(
        ConfirmationState.Pending,
        ConfirmationState.Rejected
      )
    )

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<VerifyConfirmation> {
        onContinue()
      }

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<TransactionCanceledBodyModel>(TxVerificationEventTrackerScreenId.VERIFICATION_REJECTED) {
        onExit()
      }
    }
    onBackCalls.awaitItem()
  }

  test("Verification expired") {
    verificationFlag.setFlagValue(true)
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    txVerificationServiceFake.requireVerification = true
    txVerificationServiceFake.verificationResult = Ok(
      flowOf(
        ConfirmationState.Pending,
        ConfirmationState.Expired
      )
    )

    transactionPriorityPreference.preference.shouldBeNull()
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<VerifyConfirmation> {
        onContinue()
      }

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<TransactionCanceledBodyModel>(TxVerificationEventTrackerScreenId.VERIFICATION_EXPIRED) {
        onExit()
      }
    }
    onBackCalls.awaitItem()
  }

  test("[app & server] failure to sign with app key presents error") {
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Err(BdkError.Generic(Exception(""), null))
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      // ReceivedBdkError
      awaitBody<FormBodyModel> {
        expectGenericErrorMessage()
        clickPrimaryButton()
      }

      onExitCalls.awaitItem()
    }

    transactionPriorityPreference.preference.shouldBeNull()
  }

  test("[app & server] successfully signing, but failing to broadcast succeeds") {
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    bitcoinWalletService.broadcastError = BdkError.Generic(Exception(""), null)
    mobilePayService.keysetId =
      FullAccountMock.keybox.activeSpendingKeyset.f8eSpendingKeyset.keysetId
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithServer
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      mobilePayService.signPsbtGrants.awaitItem().shouldBeNull()

      // Signing and broadcasting now have independent loading models so the signing effect
      // can remain in composition while hardware authorization is visible.
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      bitcoinWalletService.broadcastedPsbts.test {
        awaitUntil { it.isNotEmpty() }.shouldContainExactly(mobilePayService.signPsbtCalls.awaitItem())
      }
    }

    spendingWallet.syncCalls.awaitItem()
    transactionPriorityPreference.preference.shouldBe(preferenceToSet)
    onTransferInitiatedCalls.awaitItem()
  }

  test("[app & server] failure to sign with server key presents error") {
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    mobilePayService.signPsbtWithMobilePayResult = Err(NetworkError(Error("oops")))
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithServer
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      mobilePayService.signPsbtGrants.awaitItem().shouldBeNull()

      // ReceivedServerSigningError
      awaitBody<FormBodyModel> {
        with(header.shouldNotBeNull()) {
          headline.shouldBe("We couldn’t send this as a mobile-only transaction")
          sublineModel.shouldNotBeNull().string.shouldBe(
            "Please use your hardware device to confirm this transaction."
          )
        }
        with(primaryButton.shouldNotBeNull()) {
          text.shouldBe("Continue")
          onClick()
        }
      }

      // SigningWithHardware
      awaitBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUIStateMachineId
      )
    }

    mobilePayService.signPsbtCalls.awaitItem()

    transactionPriorityPreference.preference.shouldBeNull()
  }

  test("broadcast failure after server-to-hardware fallback shows error instead of success") {
    val preferenceToSet = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)
    mobilePayService.signPsbtWithMobilePayResult = Err(NetworkError(Error("fee too low")))
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable
    bitcoinWalletService.broadcastError = BdkError.Electrum(Exception(""), null)

    stateMachine.test(
      props.copy(
        selectedPriority = preferenceToSet
      )
    ) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        clickPrimaryButton()
      }

      // SigningWithServer (fails)
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      mobilePayService.signPsbtGrants.awaitItem().shouldBeNull()

      // ReceivedServerSigningError - user clicks Continue to fallback to hardware
      awaitBody<FormBodyModel> {
        with(header.shouldNotBeNull()) {
          headline.shouldBe("We couldn’t send this as a mobile-only transaction")
          sublineModel.shouldNotBeNull().string.shouldBe(
            "Please use your hardware device to confirm this transaction."
          )
        }
        with(primaryButton.shouldNotBeNull()) {
          text.shouldBe("Continue")
          onClick()
        }
      }

      // SigningWithHardware (succeeds)
      awaitBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUIStateMachineId
      ) {
        onSuccess(appAndHwSignedPsbt)
      }

      // BroadcastingTransaction (fails)
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      bitcoinWalletService.broadcastedPsbts.test {
        awaitUntil { it.isNotEmpty() }.shouldContainExactly(appAndHwSignedPsbt)
      }

      // Should show error screen
      awaitBody<FormBodyModel> {
        expectGenericErrorMessage()
        clickPrimaryButton()
      }
      onExitCalls.awaitItem()
    }

    mobilePayService.signPsbtCalls.awaitItem()

    // Transaction priority should not be set since broadcast failed
    transactionPriorityPreference.preference.shouldBeNull()
  }
}

fun FormBodyModel.expectGenericErrorMessage() {
  with(header.shouldNotBeNull()) {
    headline.shouldBe("We couldn’t send this transaction")
    sublineModel.shouldNotBeNull().string.shouldBe(
      "We are looking into this. Please try again later."
    )
  }
  with(primaryButton.shouldNotBeNull()) {
    text.shouldBe("Done")
  }
}
