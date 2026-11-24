package build.wallet.statemachine.send.choosecoins

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimatorMock
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.SIXTY_MINUTES
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.THIRTY_MINUTES
import build.wallet.bitcoin.transactions.InsufficientFundsForSendError
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.account.FullAccount
import build.wallet.coroutines.turbine.turbines
import build.wallet.ktor.result.HttpError
import build.wallet.money.BitcoinMoney
import build.wallet.statemachine.BodyStateMachineMock
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiError
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiProps
import build.wallet.statemachine.transactions.fee.FeeEstimationErrorUiStateMachine
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilBodyMock
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation

class SendCoinSelectionUiStateMachineImplTests : FunSpec({
  val chooseCoinsUiStateMachine =
    object : ChooseCoinsUiStateMachine,
      ScreenStateMachineMock<ChooseCoinsUiProps>("choose-coins") {}
  val feeEstimationErrorUiStateMachine =
    object : FeeEstimationErrorUiStateMachine,
      BodyStateMachineMock<FeeEstimationErrorUiProps>("fee-estimation-error") {}
  val bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock()
  val bitcoinTransactionFeeEstimator = BitcoinTransactionFeeEstimatorMock()
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val frozenOutPointsReader = FrozenOutPointsReaderFake()

  val stateMachine = SendCoinSelectionUiStateMachineImpl(
    chooseCoinsUiStateMachine = chooseCoinsUiStateMachine,
    bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
    bitcoinTransactionFeeEstimator = bitcoinTransactionFeeEstimator,
    bitcoinWalletService = bitcoinWalletService,
    feeEstimationErrorUiStateMachine = feeEstimationErrorUiStateMachine,
    frozenOutPointsReader = frozenOutPointsReader
  )

  val onBackCalls = turbines.create<Unit>("onBack")
  val onExitCalls = turbines.create<Unit>("onExit")
  val onSelectionChangedCalls = turbines.create<SelectionChange>("onSelectionChanged")

  val props = SendCoinSelectionUiProps(
    account = FullAccountMock,
    recipientAddress = someBitcoinAddress,
    sendAmount = ExactAmount(BitcoinMoney.sats(35_000)),
    selectedPriority = THIRTY_MINUTES,
    selectedOutPoints = emptySet(),
    currentInputs = setOf(automaticInput),
    usePreBuiltPsbts = false,
    preBuiltInputs = emptySet(),
    onBack = { onBackCalls.add(Unit) },
    onExit = { onExitCalls.add(Unit) },
    onSelectionChanged = { selectedOutPoints, fees, preBuiltPsbts ->
      onSelectionChangedCalls.add(SelectionChange(selectedOutPoints, fees, preBuiltPsbts))
    }
  )

  beforeTest {
    bitcoinFeeRateEstimator.reset()
    bitcoinTransactionFeeEstimator.feesResult = Ok(allFees)
    bitcoinTransactionFeeEstimator.latestSelectedOutPoints = null
    bitcoinWalletService.reset()
    frozenOutPointsReader.reset()
  }

  test("opens the choose-coins screen with the coins the transaction spends under automatic") {
    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        sendAmount.shouldBe(props.sendAmount)
        feeRate.shouldBe(FeeRate(2.0f))
        currentSelection.shouldBe(setOf(automaticInput))
        insufficientSelection.shouldBe(emptySet())
      }
    }
  }

  test("opens the choose-coins screen with the coins the customer chose earlier") {
    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA), selectedPriority = FASTEST)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        feeRate.shouldBe(FeeRate(3.0f))
        currentSelection.shouldBe(setOf(coinA))
      }
    }
  }

  test("opens the choose-coins screen without a fee rate when fee rates can't load") {
    bitcoinFeeRateEstimator.getEstimatedFeeRateResult = Err(HttpError.NetworkError(Throwable()))

    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        feeRate.shouldBeNull()
      }
    }
  }

  test("choosing coins rebuilds the fees for them") {
    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA, coinB))
      }
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(setOf(coinA, coinB), allFees, preBuiltPsbts = null)
      )
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBe(setOf(coinA, coinB))
    }
  }

  test("choosing coins rebuilds the pre-built PSBTs for them") {
    val psbts = PsbtsForSendAmount(
      fastest = null,
      thirtyMinutes = PsbtMock.copy(fee = Fee(BitcoinMoney.sats(2_000))),
      sixtyMinutes = PsbtMock.copy(fee = Fee(BitcoinMoney.sats(1_000)))
    )
    bitcoinWalletService.createPsbtsForSendAmountResult = Ok(psbts)

    stateMachine.test(props.copy(usePreBuiltPsbts = true)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA))
      }
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(
          selectedOutPoints = setOf(coinA),
          fees = mapOf(
            THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
            SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
          ),
          preBuiltPsbts = psbts
        )
      )
      bitcoinWalletService.latestCreatePsbtsSelectedOutPoints.shouldBe(setOf(coinA))
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBeNull()
    }
  }

  test("choosing the same coins goes back without rebuilding") {
    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA))) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA))
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onBackCalls.awaitItem()
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBeNull()
    }
  }

  test("choosing the coins automatic selection spends goes back without rebuilding") {
    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(automaticInput))
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onBackCalls.awaitItem()
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBeNull()
    }
  }

  test("leaving after locking a coin automatic selection spends rebuilds the pre-built PSBTs") {
    val psbts = PsbtsForSendAmount(
      fastest = null,
      thirtyMinutes = PsbtMock.copy(fee = Fee(BitcoinMoney.sats(2_000))),
      sixtyMinutes = PsbtMock.copy(fee = Fee(BitcoinMoney.sats(1_000)))
    )
    bitcoinWalletService.createPsbtsForSendAmountResult = Ok(psbts)

    stateMachine.test(props.copy(usePreBuiltPsbts = true)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        // The customer locks the coin from its details, then leaves.
        frozenOutPointsReader.freeze(automaticInput)
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )
      // Rebuilding without it.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(
          selectedOutPoints = emptySet(),
          fees = mapOf(
            THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
            SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
          ),
          preBuiltPsbts = psbts
        )
      )
      bitcoinWalletService.latestCreatePsbtsSelectedOutPoints.shouldBe(emptySet())
    }
  }

  test("leaving after locking a coin only a faster pre-built PSBT spends rebuilds the PSBTs") {
    val psbts = PsbtsForSendAmount(
      fastest = null,
      thirtyMinutes = PsbtMock.copy(fee = Fee(BitcoinMoney.sats(2_000))),
      sixtyMinutes = PsbtMock.copy(fee = Fee(BitcoinMoney.sats(1_000)))
    )
    bitcoinWalletService.createPsbtsForSendAmountResult = Ok(psbts)

    // The 30-minute PSBT the coin step shows spends automaticInput. The fastest one also spends
    // coinB.
    val preBuiltProps = props.copy(
      usePreBuiltPsbts = true,
      preBuiltInputs = setOf(automaticInput, coinB)
    )
    stateMachine.test(preBuiltProps) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        frozenOutPointsReader.freeze(coinB)
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )
      // Rebuilding without it.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(
          selectedOutPoints = emptySet(),
          fees = mapOf(
            THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
            SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
          ),
          preBuiltPsbts = psbts
        )
      )
      bitcoinWalletService.latestCreatePsbtsSelectedOutPoints.shouldBe(emptySet())
    }
  }

  test("leaving after locking a chosen coin rebuilds without it") {
    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA, coinB))) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        frozenOutPointsReader.freeze(coinA)
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )
      // Rebuilding without it.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(setOf(coinB), allFees, preBuiltPsbts = null)
      )
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBe(setOf(coinB))
    }
  }

  test("leaving after locking every chosen coin chooses again instead of switching to automatic") {
    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA))) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        frozenOutPointsReader.freeze(coinA)
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      // No coins would mean automatic selection, so nothing is rebuilt until the customer chooses.
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        currentSelection.shouldBe(emptySet())
        bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBeNull()
        onUseAutomatic()
      }
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(emptySet(), allFees, preBuiltPsbts = null)
      )
    }
  }

  test("locking every chosen coin, then Back twice, leaves the coin step") {
    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA))) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        frozenOutPointsReader.freeze(coinA)
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        currentSelection.shouldBe(emptySet())
        onBack()
      }

      onExitCalls.awaitItem()
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBeNull()
    }
  }

  test("Back still leaves the coin step after Auto select fails with every chosen coin locked") {
    bitcoinWalletService.createPsbtsForSendAmountResult =
      Err(InsufficientFundsForSendError("Insufficient funds"))

    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA), usePreBuiltPsbts = true)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        frozenOutPointsReader.freeze(coinA)
        onBack()
      }
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onUseAutomatic()
      }
      awaitUntilBodyMock<FeeEstimationErrorUiProps> {
        error.shouldBe(FeeEstimationErrorUiError.InsufficientFunds)
        onBack()
      }
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onBack()
      }

      onExitCalls.awaitItem()
    }
  }

  test("leaving after locking a coin the send doesn't spend goes back without rebuilding") {
    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        frozenOutPointsReader.freeze(coinA)
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onBackCalls.awaitItem()
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBeNull()
    }
  }

  test("under automatic selection, leaving after unlocking a coin rebuilds the send-all fees") {
    frozenOutPointsReader.freeze(coinA)

    stateMachine.test(props.copy(sendAmount = SendAll)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        // The customer unlocks the coin from its details, then leaves.
        frozenOutPointsReader.result = Ok(emptySet())
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )
      // Rebuilding so the send-all spends it too.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(emptySet(), allFees, preBuiltPsbts = null)
      )
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBe(emptySet())
    }
  }

  test("under automatic selection, Auto select after an unlock rebuilds the pre-built PSBTs") {
    val psbts = PsbtsForSendAmount(
      fastest = null,
      thirtyMinutes = PsbtMock.copy(fee = Fee(BitcoinMoney.sats(2_000))),
      sixtyMinutes = PsbtMock.copy(fee = Fee(BitcoinMoney.sats(1_000)))
    )
    bitcoinWalletService.createPsbtsForSendAmountResult = Ok(psbts)
    frozenOutPointsReader.freeze(coinA, coinB)

    stateMachine.test(props.copy(sendAmount = SendAll, usePreBuiltPsbts = true)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        // The customer unlocks coinA from its details, then picks Auto select.
        frozenOutPointsReader.freeze(coinB)
        onUseAutomatic()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )
      // Rebuilding so the PSBTs can spend it.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(
          selectedOutPoints = emptySet(),
          fees = mapOf(
            THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
            SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
          ),
          preBuiltPsbts = psbts
        )
      )
      bitcoinWalletService.latestCreatePsbtsSelectedOutPoints.shouldBe(emptySet())
    }
  }

  test("with chosen coins, leaving after unlocking a coin goes back without rebuilding") {
    frozenOutPointsReader.freeze(coinB)

    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA))) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        // The send only spends the chosen coins, so an unlocked coin doesn't change it.
        frozenOutPointsReader.result = Ok(emptySet())
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onBackCalls.awaitItem()
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBeNull()
    }
  }

  test("leaving rebuilds when locks can't be read") {
    frozenOutPointsReader.result = Err(Error("can't read"))

    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onBack()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )
      // Rebuilding without it.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(emptySet(), allFees, preBuiltPsbts = null)
      )
    }
  }

  test("back while updating the transaction cancels the rebuild and returns to choosing coins") {
    val feesRequested = CompletableDeferred<Unit>()
    val neverCompletingFeeEstimator = object : BitcoinTransactionFeeEstimator {
      override suspend fun getFeesForTransaction(
        priorities: List<EstimatedTransactionPriority>,
        account: FullAccount,
        recipientAddress: BitcoinAddress,
        amount: BitcoinTransactionSendAmount,
        selectedOutPoints: Set<BdkOutPoint>,
        preselectedInputs: Set<BdkTxIn>,
      ): Result<Map<EstimatedTransactionPriority, Fee>, FeeEstimationError> {
        feesRequested.complete(Unit)
        awaitCancellation()
      }
    }
    val stateMachineWithSlowFees = SendCoinSelectionUiStateMachineImpl(
      chooseCoinsUiStateMachine = chooseCoinsUiStateMachine,
      bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
      bitcoinTransactionFeeEstimator = neverCompletingFeeEstimator,
      bitcoinWalletService = bitcoinWalletService,
      feeEstimationErrorUiStateMachine = feeEstimationErrorUiStateMachine,
      frozenOutPointsReader = frozenOutPointsReader
    )

    stateMachineWithSlowFees.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA))
      }
      feesRequested.await()
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      ) {
        onBack.shouldNotBeNull().invoke()
      }

      awaitUntilBodyMock<ChooseCoinsUiProps> {
        currentSelection.shouldBe(setOf(coinA))
        insufficientSelection.shouldBe(emptySet())
      }
    }
  }

  test("auto select rebuilds the fees without a selection") {
    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA))) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onUseAutomatic()
      }
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onSelectionChangedCalls.awaitItem().shouldBe(
        SelectionChange(emptySet(), allFees, preBuiltPsbts = null)
      )
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBe(emptySet())
    }
  }

  test("auto select goes back when the send already selects coins automatically") {
    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onUseAutomatic()
      }
      // Checking whether a coin it spends was locked.
      awaitUntilBody<LoadingSuccessBodyModel>(
        ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_UPDATING_TRANSACTION
      )

      onBackCalls.awaitItem()
      bitcoinTransactionFeeEstimator.latestSelectedOutPoints.shouldBeNull()
    }
  }

  test("goes back to choosing coins when the chosen coins can't fund the arrival time") {
    // The coins fund the slowest arrival time, but not the one the customer picked.
    bitcoinTransactionFeeEstimator.feesResult = Ok(mapOf(SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))))

    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA))
      }
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        currentSelection.shouldBe(setOf(coinA))
        insufficientSelection.shouldBe(setOf(coinA))
      }
    }
  }

  test("goes back to choosing coins when the chosen coins can't fund any arrival time") {
    bitcoinTransactionFeeEstimator.feesResult = Err(FeeEstimationError.InsufficientFundsError)

    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA))
      }
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        insufficientSelection.shouldBe(setOf(coinA))
      }
    }
  }

  test("goes back to choosing coins when the chosen coins can't fund the pre-built PSBTs") {
    bitcoinWalletService.createPsbtsForSendAmountResult =
      Err(InsufficientFundsForSendError("Selected UTXOs do not contain enough spendable value."))

    stateMachine.test(props.copy(usePreBuiltPsbts = true)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA))
      }
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        insufficientSelection.shouldBe(setOf(coinA))
      }
    }
  }

  test("goes back to choosing coins when there's no pre-built PSBT for the arrival time") {
    bitcoinWalletService.createPsbtsForSendAmountResult = Ok(
      PsbtsForSendAmount(fastest = null, thirtyMinutes = null, sixtyMinutes = PsbtMock)
    )

    stateMachine.test(props.copy(usePreBuiltPsbts = true)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA))
      }
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        insufficientSelection.shouldBe(setOf(coinA))
      }
    }
  }

  test("shows the fee error when rebuilding fails for another reason, and back returns") {
    bitcoinTransactionFeeEstimator.feesResult =
      Err(FeeEstimationError.CannotGetFeesError(isConnectivityError = true))

    stateMachine.test(props) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onCoinsChosen(setOf(coinA))
      }
      awaitUntilBodyMock<FeeEstimationErrorUiProps> {
        error.shouldBe(FeeEstimationErrorUiError.LoadFailed(isConnectivityError = true))
        onBack()
      }
      awaitBodyMock<ChooseCoinsUiProps> {
        currentSelection.shouldBe(setOf(coinA))
        insufficientSelection.shouldBe(emptySet())
      }
    }
  }

  test("shows insufficient funds when automatic selection can't fund the arrival time") {
    bitcoinWalletService.createPsbtsForSendAmountResult =
      Err(InsufficientFundsForSendError("Insufficient funds"))

    stateMachine.test(props.copy(selectedOutPoints = setOf(coinA), usePreBuiltPsbts = true)) {
      awaitUntilBodyMock<ChooseCoinsUiProps> {
        onUseAutomatic()
      }
      awaitUntilBodyMock<FeeEstimationErrorUiProps> {
        error.shouldBe(FeeEstimationErrorUiError.InsufficientFunds)
      }
    }
  }
})

private data class SelectionChange(
  val selectedOutPoints: Set<BdkOutPoint>,
  val fees: Map<EstimatedTransactionPriority, Fee>,
  val preBuiltPsbts: PsbtsForSendAmount?,
)

private val allFees = mapOf(
  FASTEST to Fee(BitcoinMoney.sats(3_000)),
  THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
  SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
)

private val automaticInput = BdkOutPoint(txid = "a".repeat(64), vout = 0u)
private val coinA = BdkOutPoint(txid = "b".repeat(64), vout = 0u)
private val coinB = BdkOutPoint(txid = "b".repeat(64), vout = 1u)
