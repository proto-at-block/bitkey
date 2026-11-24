package build.wallet.statemachine.send

import bitkey.account.AccountConfigServiceFake
import bitkey.verification.TxVerificationServiceFake
import build.wallet.availability.AppFunctionalityServiceFake
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.*
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.bitcoin.transactions.TransactionPriorityPreferenceFake
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.compose.collections.emptyImmutableList
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.TxVerificationFeatureFlag
import build.wallet.limit.MobilePayServiceMock
import build.wallet.money.BitcoinMoney
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.changecommitment.ChangeCommitmentAuthorizationUiProps
import build.wallet.statemachine.changecommitment.ChangeCommitmentAuthorizationUiStateMachine
import build.wallet.statemachine.StateMachineMock
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachineTester
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormMainContentModel.DataList
import build.wallet.statemachine.core.test
import build.wallet.statemachine.send.fee.FeeOptionListUiStateMachineFake
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcSessionUiProps
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcSessionUiStateMachineMock
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.clickPrimaryButton
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.immutableMapOf

/**
 * Covers the transfer confirmation for coins the customer chose in the send flow's coin step. The
 * confirmation flow itself is covered by [TransferConfirmationUiStateMachineImplRegularTests].
 */
class TransferConfirmationUiStateMachineImplCoinSelectionTests : FunSpec({
  val transactionDetailsCardUiStateMachine = object : TransactionDetailsCardUiStateMachine,
    StateMachineMock<TransactionDetailsCardUiProps, TransactionDetailsModel>(
      initialModel = TransactionDetailsModel(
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
    ) {}
  val signTransactionNfcSessionUiStateMachine =
    SignTransactionNfcSessionUiStateMachineMock("sign-txn-nfc-coin-selection")
  val transactionPriorityPreference = TransactionPriorityPreferenceFake()
  val spendingWallet = SpendingWalletMock(turbines::create)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val mobilePayService = MobilePayServiceMock(turbines::create)
  val appFunctionalityService = AppFunctionalityServiceFake()
  val txVerificationService = TxVerificationServiceFake()
  val verificationFlag = TxVerificationFeatureFlag(FeatureFlagDaoFake())
  val accountConfigService = AccountConfigServiceFake()

  val stateMachine = TransferConfirmationUiStateMachineImpl(
    transactionDetailsCardUiStateMachine = transactionDetailsCardUiStateMachine,
    signTransactionNfcSessionUiStateMachine = signTransactionNfcSessionUiStateMachine,
    transactionPriorityPreference = transactionPriorityPreference,
    feeOptionListUiStateMachine = FeeOptionListUiStateMachineFake(),
    bitcoinWalletService = bitcoinWalletService,
    mobilePayService = mobilePayService,
    changeCommitmentAuthorizationUiStateMachine =
      object : ChangeCommitmentAuthorizationUiStateMachine,
      ScreenStateMachineMock<ChangeCommitmentAuthorizationUiProps>("send-change-authorization") {},
    appFunctionalityService = appFunctionalityService,
    accountConfigService = accountConfigService,
    txVerificationService = txVerificationService,
    txVerificationFeatureFlag = verificationFlag
  )

  val props = TransferConfirmationUiProps(
    account = FullAccountMock,
    variant = TransferConfirmationScreenVariant.Regular,
    selectedPriority = THIRTY_MINUTES,
    recipientAddress = someBitcoinAddress,
    sendAmount = ExactAmount(BitcoinMoney.sats(50_000)),
    fees = allFees,
    exchangeRates = emptyImmutableList(),
    onTransferInitiated = { _, _ -> },
    onTransferFailed = {},
    onBack = {},
    onExit = {}
  )

  beforeTest {
    spendingWallet.reset()
    transactionPriorityPreference.reset()
    bitcoinWalletService.reset()
    bitcoinWalletService.spendingWallet.value = spendingWallet
    bitcoinWalletService.transactionsData.value = TransactionsDataMock
    mobilePayService.reset()
    appFunctionalityService.reset()
    accountConfigService.reset()
    txVerificationService.reset()
    verificationFlag.reset()
  }

  test("the confirmation has no Coins row, since coins are chosen in an earlier step") {
    stateMachine.test(props.copy(selectedOutPoints = setOf(walletCoin))) {
      awaitConfirmation(mobilePayService) {
        dataRows().none { it.title == "Coins" }.shouldBe(true)
      }
    }
  }

  test("the PSBTs spend the chosen coins") {
    stateMachine.test(props.copy(selectedOutPoints = setOf(walletCoin))) {
      awaitConfirmation(mobilePayService) {
        spendingWallet.lastCreateSignedPsbtConstructionType
          .shouldBeTypeOf<PsbtConstructionMethod.Regular>()
          .coinSelectionStrategy
          .shouldBe(CoinSelectionStrategy.ManuallySelected(setOf(walletCoin)))
      }
    }
  }

  test("chosen coins that fund only the slower speeds can still change between them") {
    val chosen = setOf(walletCoin, otherCoin)
    val slowerFees = immutableMapOf(
      THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
      SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
    )

    stateMachine.test(props.copy(selectedOutPoints = chosen, fees = slowerFees)) {
      awaitConfirmation(mobilePayService) {
        arrivalTimeRow().onClick.shouldNotBeNull()
      }
    }
  }

  test("in the pre-built PSBT flow, the confirmation signs the PSBTs built for the chosen coins") {
    val chosenPsbts = PsbtsForSendAmount(
      fastest = null,
      thirtyMinutes = PsbtMock.copy(id = "chosen-thirty"),
      sixtyMinutes = PsbtMock.copy(id = "chosen-sixty")
    )
    val chosenFees = immutableMapOf(
      THIRTY_MINUTES to PsbtMock.fee,
      SIXTY_MINUTES to PsbtMock.fee
    )

    stateMachine.test(
      props.copy(selectedOutPoints = setOf(walletCoin), fees = chosenFees, preBuiltPsbts = chosenPsbts)
    ) {
      awaitConfirmation(mobilePayService) {
        clickPrimaryButton()
      }
      awaitBodyMock<SignTransactionNfcSessionUiProps>(
        id = signTransactionNfcSessionUiStateMachine.id
      ) {
        psbt.id.shouldBe("chosen-thirty")
      }
    }
  }
})

/**
 * Awaits the confirmation screen after its PSBTs are built, which checks the spending limit.
 */
private suspend fun StateMachineTester<TransferConfirmationUiProps, ScreenModel>.awaitConfirmation(
  mobilePayService: MobilePayServiceMock,
  validate: FormBodyModel.() -> Unit,
) {
  awaitUntilBody<LoadingSuccessBodyModel>()
  mobilePayService.getDailySpendingLimitStatusCalls.awaitItem()
  awaitUntilBody<FormBodyModel>(validate = validate)
}

private fun FormBodyModel.dataRows(): List<DataList.Data> =
  mainContentList.filterIsInstance<DataList>().flatMap { it.items }

private fun FormBodyModel.arrivalTimeRow(): DataList.Data = dataRows().single { it.title == "Arrival time" }

private val allFees: ImmutableMap<EstimatedTransactionPriority, Fee> = immutableMapOf(
  FASTEST to Fee(BitcoinMoney.sats(3_000)),
  THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
  SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
)

/** The coin in [TransactionsDataMock], worth 100,000 sats. */
private val walletCoin = BdkOutPoint("def", 0u)
private val otherCoin = BdkOutPoint("def", 1u)
