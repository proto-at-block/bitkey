package build.wallet.statemachine.send

import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.changecommitment.ChangeCommitmentAuthorizationUiStateMachine
import build.wallet.statemachine.changecommitment.ChangeCommitmentAuthorizationUiProps
import app.cash.turbine.test
import bitkey.account.AccountConfigServiceFake
import bitkey.account.HardwareType
import bitkey.verification.TxVerificationServiceFake
import build.wallet.availability.AppFunctionalityServiceFake
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.*
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.bitcoin.transactions.TransactionPriorityPreferenceFake
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.FullAccountConfigMock
import build.wallet.compose.collections.emptyImmutableList
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.TxVerificationFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.limit.DailySpendingLimitStatus
import build.wallet.limit.MobilePayEnabledDataMock
import build.wallet.limit.MobilePayServiceMock
import build.wallet.logging.LogLevel
import build.wallet.logging.LogWriterMock
import build.wallet.logging.Logger
import build.wallet.money.BitcoinMoney
import build.wallet.statemachine.StateMachineMock
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.LabelModel.ChunkedAddressModel
import build.wallet.statemachine.core.LabelModel.Color.ON60
import build.wallet.statemachine.core.LabelModel.StringWithStyledSubstringModel.SubstringStyle.ColorStyle
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.form.FormMainContentModel.DataList
import build.wallet.statemachine.core.form.FormMainContentModel.FeeOptionList
import build.wallet.statemachine.core.test
import build.wallet.statemachine.send.fee.FeeOptionListUiStateMachineFake
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcSessionUiProps
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcSessionUiStateMachineMock
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilBodyMock
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.ui.model.icon.IconImage
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.collections.immutable.immutableMapOf

class TransferConfirmationUiStateMachineImplRegularTests : FunSpec({

  // Initialize turbine instances with unique names incorporating the testNameSuffix
  val onTransferInitiatedCalls = turbines.create<Psbt>("transferInitiatedCalls-regular")
  val onTransferFailedCalls = turbines.create<Unit>("transferFailedCalls-regular")
  val onBackCalls = turbines.create<Unit>("backCalls-regular")
  val onExitCalls = turbines.create<Unit>("exitCalls-regular")

  // Mock PSBTs with unique IDs
  val appSignedPsbt = PsbtMock.copy(id = "app-signed-psbt-regular")
  val appAndHwSignedPsbt = PsbtMock.copy(id = "app-and-hw-signed-psbt-regular")

  // Define the initial TransactionDetailsModel
  val initialModel = TransactionDetailsModel(
    transactionSpeedText = "transactionSpeedText",
    transactionDetailModelType = TransactionDetailModelType.Regular(
      transferAmountText = "transferFiatAmountText",
      transferAmountSecondaryText = "transferAmountBtcText",
      feeAmountText = "feeFiatAmountText",
      feeAmountSecondaryText = "feeAmountBtcText",
      totalAmountPrimaryText = "totalFiatAmountText",
      totalAmountSecondaryText = "totalBitcoinAmountText"
    )
  )

  // Initialize the TransactionDetailsCardUiStateMachine
  val transactionDetailsCardUiStateMachine = object : TransactionDetailsCardUiStateMachine,
    StateMachineMock<TransactionDetailsCardUiProps, TransactionDetailsModel>(
      initialModel = initialModel
    ) {}

  // Initialize the SignTransactionNfcSessionUiStateMachine
  val signTransactionNfcSessionUiStateMachine = SignTransactionNfcSessionUiStateMachineMock("sign-txn-nfc-regular")

  // Define the TransferConfirmationUiProps with callbacks connected to the turbine instances
  val props = TransferConfirmationUiProps(
    account = FullAccountMock,
    variant = TransferConfirmationScreenVariant.Regular,
    selectedPriority = THIRTY_MINUTES,
    recipientAddress = someBitcoinAddress,
    sendAmount = ExactAmount(BitcoinMoney.sats(123_456)),
    fees = immutableMapOf(
      FASTEST to Fee(BitcoinMoney.btc(10.0)),
      THIRTY_MINUTES to Fee(BitcoinMoney.btc(2.0)),
      SIXTY_MINUTES to Fee(BitcoinMoney.btc(1.0))
    ),
    exchangeRates = emptyImmutableList(),
    onTransferInitiated = { psbt, _ -> onTransferInitiatedCalls.add(psbt) },
    onTransferFailed = { onTransferFailedCalls.add(Unit) },
    onBack = { onBackCalls.add(Unit) },
    onExit = { onExitCalls.add(Unit) }
  )

  // Initialize shared services and dependencies
  val transactionPriorityPreference = TransactionPriorityPreferenceFake()
  val spendingWallet = SpendingWalletMock(turbines::create)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val mobilePayService = MobilePayServiceMock(turbines::create)
  val feeOptionListUiStateMachine = FeeOptionListUiStateMachineFake()
  val appFunctionalityService = AppFunctionalityServiceFake()
  val txVerificationService = TxVerificationServiceFake()
  val verificationFlag = TxVerificationFeatureFlag(FeatureFlagDaoFake())
  val accountConfigService = AccountConfigServiceFake()
  val logWriter = LogWriterMock()

  // Initialize the TransferConfirmationUiStateMachineImpl with all dependencies
  val stateMachine = TransferConfirmationUiStateMachineImpl(
    transactionDetailsCardUiStateMachine = transactionDetailsCardUiStateMachine,
    signTransactionNfcSessionUiStateMachine = signTransactionNfcSessionUiStateMachine,
    transactionPriorityPreference = transactionPriorityPreference,
    feeOptionListUiStateMachine = feeOptionListUiStateMachine,
    bitcoinWalletService = bitcoinWalletService,
    mobilePayService = mobilePayService,
    changeCommitmentAuthorizationUiStateMachine =
      object : ChangeCommitmentAuthorizationUiStateMachine,
      ScreenStateMachineMock<ChangeCommitmentAuthorizationUiProps>("send-change-authorization") {},
    appFunctionalityService = appFunctionalityService,
    accountConfigService = accountConfigService,
    txVerificationService = txVerificationService,
    txVerificationFeatureFlag = verificationFlag,
  )

  // Reset mocks before each test
  beforeTest {
    logWriter.clear()
    Logger.configure(
      tag = "Test",
      minimumLogLevel = LogLevel.Verbose,
      logWriters = listOf(logWriter)
    )
    spendingWallet.reset()
    transactionPriorityPreference.reset()
    bitcoinWalletService.reset()
    bitcoinWalletService.spendingWallet.value = spendingWallet
    mobilePayService.reset()
    appFunctionalityService.reset()
    accountConfigService.reset()
    txVerificationService.reset()
    verificationFlag.reset()
  }

  // Invoke the shared test function, passing in all necessary parameters
  transferConfirmationUiStateMachineTests(
    props = props,
    onTransferInitiatedCalls = onTransferInitiatedCalls,
    onBackCalls = onBackCalls,
    onExitCalls = onExitCalls,
    stateMachine = stateMachine,
    spendingWallet = spendingWallet,
    bitcoinWalletService = bitcoinWalletService,
    transactionPriorityPreference = transactionPriorityPreference,
    mobilePayService = mobilePayService,
    appSignedPsbt = appSignedPsbt,
    appAndHwSignedPsbt = appAndHwSignedPsbt,
    signTransactionNfcSessionUIStateMachineId = signTransactionNfcSessionUiStateMachine.id,
    txVerificationServiceFake = txVerificationService,
    verificationFlag = verificationFlag
  )

  listOf(ExactAmount(BitcoinMoney.sats(9_500)), SendAll).forEach { sendAmount ->
    test("$sendAmount requires hardware when payment fits but payment plus fee exceeds the limit") {
      val psbt = PsbtMock.copy(amountSats = 9_500UL, fee = Fee(BitcoinMoney.sats(1_000)))
      mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
      mobilePayService.onGetDailySpendingLimitStatus = { amount ->
        if (amount <= BitcoinMoney.sats(10_000)) {
          DailySpendingLimitStatus.MobilePayAvailable
        } else {
          DailySpendingLimitStatus.RequiresHardware
        }
      }

      stateMachine.test(props.copy(
        sendAmount = sendAmount,
        preBuiltPsbts = PsbtsForSendAmount(psbt, psbt, psbt)
      )) {
        awaitUntilBody<TransferConfirmationScreenModel> {
          requiresHardware.shouldBe(true)
        }
        mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
          .shouldBe(BitcoinMoney.sats(10_500))
        cancelAndIgnoreRemainingEvents()
      }
    }
  }

  test("changing fee priority rechecks Mobile Pay against the selected PSBT total") {
    val lowerFee = PsbtMock.copy(amountSats = 9_500UL, fee = Fee(BitcoinMoney.sats(200)))
    val higherFee = lowerFee.copy(id = "higher-fee", fee = Fee(BitcoinMoney.sats(1_000)))
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.onGetDailySpendingLimitStatus = { amount ->
      if (amount <= BitcoinMoney.sats(10_000)) {
        DailySpendingLimitStatus.MobilePayAvailable
      } else {
        DailySpendingLimitStatus.RequiresHardware
      }
    }

    stateMachine.test(props.copy(
      preBuiltPsbts = PsbtsForSendAmount(higherFee, lowerFee, lowerFee)
    )) {
      awaitUntilBody<TransferConfirmationScreenModel> {
        requiresHardware.shouldBe(false)
        onArrivalTimeClick.shouldNotBeNull().invoke()
      }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
        .shouldBe(BitcoinMoney.sats(9_700))
      awaitUntil { it.bottomSheetModel != null }
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull().onOptionSelected(FASTEST)
      // Selecting a fee hides the sheet and changes the priority in separate writes, so a model
      // with the sheet hidden and the old fee can come first.
      awaitUntilBody<TransferConfirmationScreenModel>(matching = { it.requiresHardware })
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
        .shouldBe(BitcoinMoney.sats(10_500))
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a fee-priority increase crossing the verification threshold prompts verification") {
    val lowerFee = PsbtMock.copy(amountSats = 9_500UL, fee = Fee(BitcoinMoney.sats(200)))
    val higherFee = lowerFee.copy(id = "higher-fee", fee = Fee(BitcoinMoney.sats(1_000)))
    verificationFlag.setFlagValue(true)
    txVerificationService.verificationAmountThreshold = BitcoinMoney.sats(10_000)

    stateMachine.test(props.copy(
      preBuiltPsbts = PsbtsForSendAmount(higherFee, lowerFee, lowerFee)
    )) {
      awaitUntilBody<TransferConfirmationScreenModel> {
        onArrivalTimeClick.shouldNotBeNull().invoke()
      }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
      awaitUntil { it.bottomSheetModel != null }
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull().onOptionSelected(FASTEST)
      awaitUntilBody<VerifyConfirmation> {}
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("send confirmation header uses alternating QR-style address colors") {
    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(PsbtMock.amountBtc + props.fees.getValue(props.selectedPriority).amount)

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<TransferConfirmationScreenModel> {
        with(header.shouldNotBeNull()) {
          headline.shouldBe("Send your transfer")
          with(sublineModel.shouldNotBeNull().shouldBeTypeOf<ChunkedAddressModel>()) {
            string.shouldBe(props.recipientAddress.chunkedAddress())
            styledSubstrings.first().style.shouldBe(ColorStyle(ON60))
          }
        }
      }
    }
  }

  test("[app & hw] successful signing syncs, broadcasts, calls onTransferInitiated") {
    val transactionPriority = FASTEST
    spendingWallet.createSignedPsbtResult = Ok(appSignedPsbt)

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
        header.shouldNotBeNull().iconModel.shouldNotBeNull().iconImage.shouldBe(
          IconImage.LocalImage(
            Icon.Bitcoin
          )
        )
        header.shouldNotBeNull().headline.shouldBe("Send your transfer")

        mainContentList[0].shouldBeTypeOf<FormMainContentModel.Spacer>()

        // Correct title
        mainContentList[1]
          .shouldNotBeNull()
          .shouldBeTypeOf<DataList>()
          .items[0]
          .title.shouldBe("Arrival time")

        // Only show transfer amount and fee.
        mainContentList[2]
          .shouldNotBeNull()
          .shouldBeTypeOf<DataList>()
          .items.size.shouldBe(2)

        clickPrimaryButton()
      }

      // SigningWithHardware
      awaitBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUiStateMachine.id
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

    transactionPriorityPreference.preference.shouldBe(transactionPriority)
    onTransferInitiatedCalls.awaitItem()
  }

  test("Transaction details update after selecting a new fee from sheet") {
    stateMachine.test(props) {
      // CreatingAppSignedPsbt
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(PsbtMock.amountBtc + props.fees.getValue(props.selectedPriority).amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        transactionDetailsCardUiStateMachine.props
          .transactionDetails
          .feeAmount
          .shouldBe(BitcoinMoney.btc(2.0))

        with(mainContentList[1].shouldBeTypeOf<DataList>()) {
          items[0].onClick.shouldNotBeNull().invoke()
        }
      }

      with(awaitItem().bottomSheetModel.shouldNotBeNull()) {
        with(body.shouldBeInstanceOf<FormBodyModel>()) {
          mainContentList[0].shouldBeTypeOf<FeeOptionList>()
            .options[0]
            .onClick
            .shouldNotBeNull()
            .invoke()
        }
      }

      awaitBody<FormBodyModel> {
        transactionDetailsCardUiStateMachine.props
          .transactionDetails
          .feeAmount
          .shouldBe(BitcoinMoney.btc(BigDecimal.TEN))
      }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
        .shouldBe(PsbtMock.amountBtc + props.fees.getValue(FASTEST).amount)
    }
  }

  test("without a selection, send-all PSBTs use automatic coin selection") {
    stateMachine.test(props.copy(sendAmount = SendAll)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(PsbtMock.amountBtc + props.fees.getValue(props.selectedPriority).amount)

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<FormBodyModel> {
        spendingWallet.lastCreateSignedPsbtConstructionType
          .shouldBeTypeOf<PsbtConstructionMethod.Regular>()
          .coinSelectionStrategy.shouldBe(CoinSelectionStrategy.Default)

        with(mainContentList[1].shouldBeTypeOf<DataList>()) {
          items[0].onClick.shouldNotBeNull().invoke()
        }
      }

      awaitItem().bottomSheetModel.shouldNotBeNull()
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull()
        .selectedOutPoints.shouldBe(emptySet())
    }
  }

  test("with a selection, send-all PSBTs and the fee sheet use the selected UTXOs") {
    val selectedOutPoints = setOf(BdkOutPoint("selected", 0u))

    stateMachine.test(props.copy(sendAmount = SendAll, selectedOutPoints = selectedOutPoints)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(PsbtMock.amountBtc + props.fees.getValue(props.selectedPriority).amount)

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<FormBodyModel> {
        spendingWallet.lastCreateSignedPsbtConstructionType
          .shouldBeTypeOf<PsbtConstructionMethod.Regular>()
          .coinSelectionStrategy
          .shouldBe(CoinSelectionStrategy.ManuallySelected(selectedOutPoints))

        with(mainContentList[1].shouldBeTypeOf<DataList>()) {
          items[0].onClick.shouldNotBeNull().invoke()
        }
      }

      awaitItem().bottomSheetModel.shouldNotBeNull()
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull()
        .selectedOutPoints.shouldBe(selectedOutPoints)
    }
  }

  test("with a selection, send-all checks the Mobile Pay limit against the selected UTXOs") {
    spendingWallet.createSignedPsbtResult = Ok(
      PsbtMock.copy(amountSats = 19_000UL, fee = Fee(BitcoinMoney.sats(1_000)))
    )
    val selectedUtxo = BdkUtxo(
      outPoint = BdkOutPoint("selected", 0u),
      txOut = BdkTxOut(value = 20_000u, scriptPubkey = BdkScriptMock()),
      isSpent = false
    )
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.btc(10.0)),
      utxos = Utxos(confirmed = setOf(selectedUtxo), unconfirmed = emptySet())
    )

    stateMachine.test(
      props.copy(sendAmount = SendAll, selectedOutPoints = setOf(selectedUtxo.outPoint))
    ) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      // The wallet holds 10 BTC, but the send spends only the selected 20,000 sats.
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
        .shouldBe(BitcoinMoney.sats(20_000))

      awaitBody<LoadingSuccessBodyModel>()
      awaitBody<FormBodyModel>()
    }
  }

  test("with a selection, a PSBT construction failure logs only the error type") {
    val selectedTxid = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"
    spendingWallet.createSignedPsbtResult = Err(
      BdkError.UnknownUtxo(
        cause = Error("Unknown UTXO: $selectedTxid:0"),
        message = "Unknown UTXO: $selectedTxid:0"
      )
    )

    stateMachine.test(
      props.copy(sendAmount = SendAll, selectedOutPoints = setOf(BdkOutPoint(selectedTxid, 0u)))
    ) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        expectGenericErrorMessage()
        val cause = errorData.shouldNotBeNull().cause
        cause.message.orEmpty().shouldNotContain(selectedTxid)
        cause.stackTraceToString().shouldNotContain(selectedTxid)
      }
    }

    logWriter.logs.map { it.message }.shouldContain(
      "Unable to create PSBT (error_type=UnknownUtxo, manual_selection=true)"
    )
    logWriter.logs.forEach { log ->
      log.message.shouldNotContain(selectedTxid)
      log.throwable?.stackTraceToString().orEmpty().shouldNotContain(selectedTxid)
    }
  }

  test("with the coin step's coins, a PSBT construction failure logs only the error type") {
    val shownTxid = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"
    spendingWallet.createSignedPsbtResult = Err(
      BdkError.UnknownUtxo(
        cause = Error("Unknown UTXO: $shownTxid:0"),
        message = "Unknown UTXO: $shownTxid:0"
      )
    )
    val shown =
      setOf(BdkTxIn(outpoint = BdkOutPoint(shownTxid, 0u), sequence = 0u, witness = emptyList()))

    stateMachine.test(props.copy(automaticInputs = shown)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      awaitBody<FormBodyModel> {
        expectGenericErrorMessage()
        val cause = errorData.shouldNotBeNull().cause
        cause.message.orEmpty().shouldNotContain(shownTxid)
        cause.stackTraceToString().shouldNotContain(shownTxid)
      }
    }

    logWriter.logs.map { it.message }.shouldContain(
      "Unable to create PSBT (error_type=UnknownUtxo, manual_selection=false)"
    )
    logWriter.logs.forEach { log ->
      log.message.shouldNotContain(shownTxid)
      log.throwable?.stackTraceToString().orEmpty().shouldNotContain(shownTxid)
    }
  }

  test("send-all fee sheet checks every speed against the amount at the highest fee") {
    val fees = immutableMapOf(
      FASTEST to Fee(BitcoinMoney.sats(3_000)),
      THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
      SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
    )

    stateMachine.test(props.copy(sendAmount = SendAll, fees = fees)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(BitcoinMoney.sats(12_000))

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<FormBodyModel> {
        with(mainContentList[1].shouldBeTypeOf<DataList>()) {
          items[0].onClick.shouldNotBeNull().invoke()
        }
      }

      awaitItem().bottomSheetModel.shouldNotBeNull()
      // The selected 30-minute PSBT sends 10,000 sats and pays 2,000, so the send-all spends
      // 12,000 and sends 9,000 at the highest fee.
      feeOptionListUiStateMachine.latestProps.shouldNotBeNull()
        .transactionBaseAmount.shouldBe(BitcoinMoney.sats(9_000))
    }
  }

  test("design system enabled removes top divider and uses borderless data containers") {

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(PsbtMock.amountBtc + props.fees.getValue(props.selectedPriority).amount)

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<FormBodyModel> {
        mainContentList[0].shouldBeTypeOf<FormMainContentModel.Spacer>()

        mainContentList[1]
          .shouldBeTypeOf<DataList>()
          .containerStyle
          .shouldBe(DataList.ContainerStyle.BORDERLESS)

        mainContentList[2]
          .shouldBeTypeOf<DataList>()
          .containerStyle
          .shouldBe(DataList.ContainerStyle.BORDERLESS)
      }
    }
  }

  test("W3 hardware with mobile pay shows Send button instead of Review on Bitkey") {
    accountConfigService.setActiveConfig(FullAccountConfigMock.copy(hardwareType = HardwareType.W3))
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(props) {
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(PsbtMock.amountBtc + props.fees.getValue(props.selectedPriority).amount)

      awaitUntilBody<TransferConfirmationScreenModel> {
        requiresHardwareReview.shouldBe(false)
        primaryButton.shouldNotBeNull().text.shouldBe("Send")
      }
    }
  }

  test("W3 hardware requiring hardware signing shows Review on Bitkey button") {
    accountConfigService.setActiveConfig(FullAccountConfigMock.copy(hardwareType = HardwareType.W3))
    mobilePayService.status = DailySpendingLimitStatus.RequiresHardware

    stateMachine.test(props) {
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(PsbtMock.amountBtc + props.fees.getValue(props.selectedPriority).amount)

      awaitUntilBody<TransferConfirmationScreenModel> {
        requiresHardwareReview.shouldBe(true)
        primaryButton.shouldNotBeNull().text.shouldBe("Review on Bitkey")
      }
    }
  }

  test("W1 hardware shows Send button regardless of signer") {
    accountConfigService.setActiveConfig(FullAccountConfigMock.copy(hardwareType = HardwareType.W1))
    mobilePayService.status = DailySpendingLimitStatus.RequiresHardware

    stateMachine.test(props) {
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(PsbtMock.amountBtc + props.fees.getValue(props.selectedPriority).amount)

      awaitUntilBody<TransferConfirmationScreenModel> {
        requiresHardwareReview.shouldBe(false)
        primaryButton.shouldNotBeNull().text.shouldBe("Send")
      }
    }
  }

  val sharedInputFees = immutableMapOf(
    FASTEST to Fee(BitcoinMoney.sats(5_000)),
    THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
    SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
  )

  test("without a selection, every exact-amount fee option spends a shared input") {
    val wallet = CoinSelectingSpendingWallet(spendingWallet)
    bitcoinWalletService.spendingWallet.value = wallet

    stateMachine.test(props.copy(fees = sharedInputFees)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(BitcoinMoney.sats(12_000))

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<FormBodyModel> {
        wallet.builtPsbts.map { it.fee }.shouldContainExactly(
          sharedInputFees.getValue(SIXTY_MINUTES),
          sharedInputFees.getValue(THIRTY_MINUTES),
          sharedInputFees.getValue(FASTEST)
        )
        wallet.builtPsbts.forEach { it.inputs.shouldContain(wallet.coins[0]) }
        // The fastest fee needs a second coin on top of the shared one.
        wallet.builtPsbts.last().inputs.shouldContainExactly(wallet.coins[0], wallet.coins[2])
      }
    }
  }

  test("when the slowest option fails to build, the next option's inputs are shared") {
    val wallet = CoinSelectingSpendingWallet(
      delegate = spendingWallet,
      failingFee = sharedInputFees.getValue(SIXTY_MINUTES)
    )
    bitcoinWalletService.spendingWallet.value = wallet

    stateMachine.test(props.copy(fees = sharedInputFees)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(BitcoinMoney.sats(12_000))

      awaitBody<LoadingSuccessBodyModel>()

      // The selected 30-minute option still reaches confirmation.
      awaitBody<FormBodyModel> {
        transactionDetailsCardUiStateMachine.props
          .transactionDetails
          .feeAmount
          .shouldBe(sharedInputFees.getValue(THIRTY_MINUTES).amount)

        wallet.builtPsbts.map { it.fee }.shouldContainExactly(
          sharedInputFees.getValue(THIRTY_MINUTES),
          sharedInputFees.getValue(FASTEST)
        )
        wallet.builtPsbts.forEach { it.inputs.shouldContain(wallet.coins[0]) }
      }
    }
  }

  test("under automatic selection, every fee option spends the coins the coin step showed") {
    val wallet = CoinSelectingSpendingWallet(spendingWallet)
    bitcoinWalletService.spendingWallet.value = wallet
    val shown = setOf(wallet.coins[1])

    stateMachine.test(props.copy(fees = sharedInputFees, automaticInputs = shown)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(BitcoinMoney.sats(12_000))

      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<FormBodyModel> {
        wallet.builtPsbts.map { it.fee }.shouldContainExactly(
          sharedInputFees.getValue(SIXTY_MINUTES),
          sharedInputFees.getValue(THIRTY_MINUTES),
          sharedInputFees.getValue(FASTEST)
        )
        // The slowest option spends the shown coin, and the faster ones share its inputs.
        wallet.builtPsbts.forEach { it.inputs.shouldContain(wallet.coins[1]) }
        wallet.builtPsbts.none { wallet.coins[0] in it.inputs }.shouldBe(true)
      }
    }
  }

  test("[app & server] back from broadcasting keeps the confirmed PSBT, so another fee option still shares its inputs") {
    val wallet = CoinSelectingSpendingWallet(spendingWallet)
    bitcoinWalletService.spendingWallet.value = wallet
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock
    mobilePayService.status = DailySpendingLimitStatus.MobilePayAvailable

    stateMachine.test(props.copy(fees = sharedInputFees)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(BitcoinMoney.sats(12_000))
      awaitBody<LoadingSuccessBodyModel>()

      // Confirm the 30-minute option. F8e signs and publishes it.
      awaitBody<FormBodyModel> { clickPrimaryButton() }

      // Signing and broadcasting have separate, identical-looking loading models. Await both in
      // order, so Back is invoked on the broadcasting one. On the signing one it would only
      // cancel signing and the test wouldn't exercise the broadcasting handler.
      awaitBody<LoadingSuccessBodyModel>()
      mobilePayService.signPsbtGrants.awaitItem()
      val firstConfirmed = mobilePayService.signPsbtCalls.awaitItem() as Psbt
      firstConfirmed.fee.shouldBe(sharedInputFees.getValue(THIRTY_MINUTES))
      awaitBody<LoadingSuccessBodyModel> {
        // Back from "Initiating transfer..." must not rebuild the options. A rebuild would start
        // from default coin selection again and could spend different coins.
        onBack.shouldNotBeNull().invoke()
      }
      onTransferInitiatedCalls.awaitItem()

      // The confirmation still shows the 30-minute option the customer confirmed.
      awaitUntilBody<FormBodyModel> {
        with(mainContentList[1].shouldBeTypeOf<DataList>()) {
          items[0].onClick.shouldNotBeNull().invoke()
        }
      }
      transactionDetailsCardUiStateMachine.props.transactionDetails.feeAmount
        .shouldBe(sharedInputFees.getValue(THIRTY_MINUTES).amount)

      // Switch to the fastest option and confirm it.
      with(awaitItem().bottomSheetModel.shouldNotBeNull()) {
        with(body.shouldBeInstanceOf<FormBodyModel>()) {
          mainContentList[0].shouldBeTypeOf<FeeOptionList>()
            .options[0]
            .onClick
            .shouldNotBeNull()
            .invoke()
        }
      }
      awaitUntilBody<FormBodyModel>(
        matching = {
          transactionDetailsCardUiStateMachine.props.transactionDetails.feeAmount ==
            sharedInputFees.getValue(FASTEST).amount
        }
      ) {
        clickPrimaryButton()
      }
      mobilePayService.signPsbtGrants.awaitItem()
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
        .shouldBe(BitcoinMoney.sats(15_000))
      val secondConfirmed = mobilePayService.signPsbtCalls.awaitItem() as Psbt
      secondConfirmed.fee.shouldBe(sharedInputFees.getValue(FASTEST))

      // Both confirmations spend a common coin, so the network accepts only one of them.
      firstConfirmed.inputs.intersect(secondConfirmed.inputs).shouldNotBeEmpty()
      // Each option was built once, so nothing was rebuilt.
      wallet.builtPsbts.size.shouldBe(3)
      onTransferInitiatedCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("[app & hw] back from broadcasting keeps the confirmed PSBT, so another fee option still shares its inputs") {
    val wallet = CoinSelectingSpendingWallet(spendingWallet)
    bitcoinWalletService.spendingWallet.value = wallet

    stateMachine.test(props.copy(fees = sharedInputFees)) {
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(BitcoinMoney.sats(12_000))
      awaitBody<LoadingSuccessBodyModel>()

      awaitBody<FormBodyModel> { clickPrimaryButton() }
      val firstSigned = awaitUntilBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUiStateMachine.id
      ) {
        onSuccess(appAndHwSignedPsbt)
      }.psbt
      firstSigned.fee.shouldBe(sharedInputFees.getValue(THIRTY_MINUTES))
      onTransferInitiatedCalls.awaitItem()

      awaitUntilBody<LoadingSuccessBodyModel>(
        matching = { it.message == "Initiating transfer..." }
      ) {
        onBack.shouldNotBeNull().invoke()
      }

      awaitUntilBody<FormBodyModel> {
        with(mainContentList[1].shouldBeTypeOf<DataList>()) {
          items[0].onClick.shouldNotBeNull().invoke()
        }
      }
      with(awaitItem().bottomSheetModel.shouldNotBeNull()) {
        with(body.shouldBeInstanceOf<FormBodyModel>()) {
          mainContentList[0].shouldBeTypeOf<FeeOptionList>()
            .options[0]
            .onClick
            .shouldNotBeNull()
            .invoke()
        }
      }
      awaitUntilBody<FormBodyModel>(
        matching = {
          transactionDetailsCardUiStateMachine.props.transactionDetails.feeAmount ==
            sharedInputFees.getValue(FASTEST).amount
        }
      ) {
        clickPrimaryButton()
      }
      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
        .shouldBe(BitcoinMoney.sats(15_000))
      val secondSigned = awaitUntilBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUiStateMachine.id
      ) {}.psbt
      secondSigned.fee.shouldBe(sharedInputFees.getValue(FASTEST))

      firstSigned.inputs.intersect(secondSigned.inputs).shouldNotBeEmpty()
      wallet.builtPsbts.size.shouldBe(3)
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("pre-built PSBTs are used instead of creating new ones") {
    val preBuiltPsbts = build.wallet.bitcoin.transactions.PsbtsForSendAmount(
      fastest = appSignedPsbt.copy(id = "pre-built-fastest"),
      thirtyMinutes = appSignedPsbt.copy(id = "pre-built-thirty"),
      sixtyMinutes = appSignedPsbt.copy(id = "pre-built-sixty")
    )

    // Ensure createSignedPsbt is never called when using pre-built PSBTs
    spendingWallet.createSignedPsbtResult = null

    stateMachine.test(
      props.copy(preBuiltPsbts = preBuiltPsbts)
    ) {
      // CreatingAppSignedPsbt - but using pre-built PSBTs
      awaitBody<LoadingSuccessBodyModel> {
        state.shouldBe(LoadingSuccessBodyModel.State.Loading)
      }

      mobilePayService.getDailySpendingLimitStatusCalls.awaitItem().shouldBe(appSignedPsbt.amountBtc + appSignedPsbt.fee.amount)

      awaitBody<LoadingSuccessBodyModel>()

      // ViewingTransferConfirmation
      awaitBody<FormBodyModel> {
        header.shouldNotBeNull().headline.shouldBe("Send your transfer")
        clickPrimaryButton()
      }

      // SigningWithHardware
      awaitBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUiStateMachine.id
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

    onTransferInitiatedCalls.awaitItem()
  }
})

/**
 * Simulates coin selection over three coins, each enough for the send at the two slower fees in
 * `sharedInputFees` but not at the fastest. Default selection picks a different coin for each
 * build, as BDK's can, so options built independently would spend disjoint coins. Any selection
 * adds coins from the end of the list until it covers the amount and fee, the way BDK adds inputs
 * to preselected ones.
 * A build at [failingFee] fails before it selects any coins.
 */
private class CoinSelectingSpendingWallet(
  delegate: SpendingWallet,
  private val failingFee: Fee? = null,
) : SpendingWallet by delegate {
  val coins = listOf("a", "b", "c").map { txid ->
    BdkTxIn(outpoint = BdkOutPoint(txid = txid, vout = 0u), sequence = 0u, witness = emptyList())
  }

  /** The PSBTs built successfully, in build order. */
  val builtPsbts = mutableListOf<Psbt>()

  private var nextDefaultCoin = 0

  override suspend fun createSignedPsbt(
    constructionType: PsbtConstructionMethod,
  ): Result<Psbt, Throwable> {
    val method = constructionType.shouldBeTypeOf<PsbtConstructionMethod.Regular>()
    val fee = method.feePolicy.shouldBeTypeOf<FeePolicy.Absolute>().fee
    if (fee == failingFee) {
      return Err(BdkError.Generic(cause = null, message = "build failed"))
    }

    val needed = method.amount.shouldBeTypeOf<ExactAmount>().money + fee.amount
    val inputs = when (val strategy = method.coinSelectionStrategy) {
      CoinSelectionStrategy.Default -> mutableListOf(coins[nextDefaultCoin++])
      is CoinSelectionStrategy.Preselected -> strategy.inputs.toMutableList()
      else -> error("Unexpected coin selection: $strategy")
    }
    while (BitcoinMoney.sats(COIN_VALUE_SATS * inputs.size) < needed) {
      inputs += coins.last { it !in inputs }
    }
    val psbt = PsbtMock.copy(
      id = "psbt-${fee.amount.fractionalUnitValue}",
      fee = fee,
      numOfInputs = inputs.size,
      inputs = inputs.toSet()
    )
    builtPsbts += psbt
    return Ok(psbt)
  }

  private companion object {
    const val COIN_VALUE_SATS = 127_000L
  }
}
