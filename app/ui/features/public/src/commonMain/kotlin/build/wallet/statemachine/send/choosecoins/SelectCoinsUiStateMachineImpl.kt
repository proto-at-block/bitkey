package build.wallet.statemachine.send.choosecoins

import androidx.compose.runtime.*
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimator
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.SIXTY_MINUTES
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.THIRTY_MINUTES
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.bitcoin.transactions.TransactionPriorityPreference
import build.wallet.bitcoin.transactions.getTransactionData
import build.wallet.bitcoin.transactions.spendableAmount
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.ensureNotNull
import build.wallet.logging.logWarn
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.money.currency.Currency
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.money.exchange.CurrencyConverter
import build.wallet.money.formatter.AmountDisplayText
import build.wallet.money.formatter.MoneyDisplayFormatter
import build.wallet.money.formatter.amountDisplayText
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.send.fee.defaultPriority
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.get
import com.github.michaelbull.result.onFailure

@BitkeyInject(ActivityScope::class)
class SelectCoinsUiStateMachineImpl(
  private val sendCoinSelectionUiStateMachine: SendCoinSelectionUiStateMachine,
  private val bitcoinWalletService: BitcoinWalletService,
  private val bitcoinFeeRateEstimator: BitcoinFeeRateEstimator,
  private val transactionPriorityPreference: TransactionPriorityPreference,
  private val currencyConverter: CurrencyConverter,
  private val moneyDisplayFormatter: MoneyDisplayFormatter,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
) : SelectCoinsUiStateMachine {
  @Composable
  override fun model(props: SelectCoinsUiProps): ScreenModel {
    val fiatCurrency by fiatCurrencyPreferenceRepository.fiatCurrencyPreference.collectAsState()
    var choosingCoins by remember { mutableStateOf(false) }
    // Worked out again whenever the selection changes.
    var summary: CoinsSummaryState by remember(props.selectedOutPoints, props.preBuiltPsbts) {
      mutableStateOf(CoinsSummaryState.Loading)
    }

    if (summary == CoinsSummaryState.Loading) {
      LaunchedEffect("load-coins-summary", props.selectedOutPoints, props.preBuiltPsbts) {
        summary = loadSummary(props)
      }
      return LoadingBodyModel(
        id = ChooseCoinsEventTrackerScreenId.SEND_SELECT_COINS_LOADING,
        onBack = props.onBack
      ).asModalFullScreen()
    }

    val loaded = summary as? CoinsSummaryState.Loaded
    if (choosingCoins) {
      return sendCoinSelectionUiStateMachine.model(
        SendCoinSelectionUiProps(
          account = props.account,
          recipientAddress = props.recipientAddress,
          sendAmount = props.sendAmount,
          selectedPriority = loaded?.priority ?: THIRTY_MINUTES,
          selectedOutPoints = props.selectedOutPoints,
          currentInputs = loaded?.inputs ?: props.selectedOutPoints,
          usePreBuiltPsbts = props.preBuiltPsbts != null,
          preBuiltInputs = props.preBuiltPsbts.inputsAcrossPriorities(),
          onBack = { choosingCoins = false },
          // Back from the coin step too, which drops its selection and PSBTs.
          onExit = props.onBack,
          onSelectionChanged = { selectedOutPoints, _, preBuiltPsbts ->
            choosingCoins = false
            // Worked out again even when the selection is unchanged, such as after a coin that
            // automatic selection spent was locked.
            summary = CoinsSummaryState.Loading
            props.onSelectionChanged(selectedOutPoints, preBuiltPsbts)
          }
        )
      )
    }

    val coinsIn = loaded?.coinsIn?.let { amountText(it, fiatCurrency, props) }
    val change = loaded?.change?.let { amountText(it, fiatCurrency, props) }
    return SelectCoinsBodyModel(
      onBack = props.onBack,
      coinsInText = coinsIn?.primaryAmountText,
      coinsInSecondaryText = coinsIn?.secondaryAmountText,
      changeText = change?.primaryAmountText,
      changeSecondaryText = change?.secondaryAmountText,
      onCoinsIn = { choosingCoins = true },
      onContinue = { props.onContinue(loaded?.automaticInputs.orEmpty()) }
    ).asModalFullScreen()
  }

  private fun amountText(
    amount: BitcoinMoney,
    fiatCurrency: Currency,
    props: SelectCoinsUiProps,
  ): AmountDisplayText {
    val fiatAmount = props.exchangeRates?.let { rates ->
      currencyConverter.convert(amount, fiatCurrency, rates) as? FiatMoney
    }
    return moneyDisplayFormatter.amountDisplayText(bitcoinAmount = amount, fiatAmount = fiatAmount)
  }

  /**
   * Works out the coins the send spends and the change it creates at the default arrival time,
   * the one fee selection starts on. With pre-built PSBTs, picks it the way fee selection does.
   * Otherwise, if the coins can't fund it, uses the 60-minute arrival time.
   */
  private suspend fun loadSummary(props: SelectCoinsUiProps): CoinsSummaryState {
    val defaultPriority = transactionPriorityPreference.get() ?: THIRTY_MINUTES
    val (priority, psbt) = when (val psbts = props.preBuiltPsbts) {
      null -> listOf(defaultPriority, SIXTY_MINUTES).distinct().firstNotNullOfOrNull { priority ->
        buildPsbt(props, priority)
          .onFailure { reportSummaryFailure(it) }
          .get()
          ?.let { priority to it }
      }
      else -> {
        val fees = EstimatedTransactionPriority.entries
          .mapNotNull { priority -> psbts[priority]?.let { priority to it.fee } }
          .toMap()
        val priority = fees.defaultPriority(transactionPriorityPreference.get())
        psbts[priority]?.let { priority to it }
      }
    } ?: return CoinsSummaryState.Failed

    val inputs = psbt.inputs.map { it.outpoint }.toSet()
    val coinsIn = bitcoinWalletService.getTransactionData().spendableAmount(inputs)
    // Worked out from the send amount, not the PSBT's amount, which only counts outputs to
    // addresses the wallet doesn't own. For a transfer to the wallet's own address, that's zero,
    // and the recipient output would show as change.
    val change = when (val sendAmount = props.sendAmount) {
      is ExactAmount -> coinsIn - sendAmount.money - psbt.fee.amount
      // A send-all spends every input to the recipient, with no change output.
      SendAll -> BitcoinMoney.zero()
    }
    // BDK's automatic selection can pick different coins each time it builds, so the send goes on
    // to spend the coins shown here. Pre-built PSBTs already carry them, and a send-all spends
    // every coin.
    val automaticInputs = psbt.inputs.takeIf {
      props.selectedOutPoints.isEmpty() &&
        props.preBuiltPsbts == null &&
        props.sendAmount is ExactAmount
    }
    return CoinsSummaryState.Loaded(
      priority = priority,
      inputs = inputs,
      automaticInputs = automaticInputs.orEmpty(),
      coinsIn = coinsIn,
      change = if (change.isNegative) BitcoinMoney.zero() else change
    )
  }

  /**
   * BDK error messages and their causes can include wallet amounts and outpoints, such as the
   * needed and available values on insufficient funds. Logs only the error type.
   */
  private fun reportSummaryFailure(error: Throwable) {
    logWarn {
      "Couldn't build a transfer to show its coins (error_type=${error::class.simpleName})"
    }
  }

  private suspend fun buildPsbt(
    props: SelectCoinsUiProps,
    priority: EstimatedTransactionPriority,
  ): Result<Psbt, Throwable> =
    coroutineBinding {
      val feeRate = bitcoinFeeRateEstimator
        .getEstimatedFeeRates(props.account.config.bitcoinNetworkType)
        .bind()
        .forPriority(priority)
      val wallet = bitcoinWalletService.spendingWallet().value
      ensureNotNull(wallet) { Error("No spending wallet found.") }
      wallet.createPsbt(
        recipientAddress = props.recipientAddress,
        amount = props.sendAmount,
        feePolicy = FeePolicy.Rate(feeRate),
        coinSelectionStrategy = when {
          props.selectedOutPoints.isEmpty() -> CoinSelectionStrategy.Default
          else -> CoinSelectionStrategy.ManuallySelected(props.selectedOutPoints)
        }
      ).bind()
    }
}

/** The coins any of these PSBTs spend. A faster option can spend a coin the others don't. */
private fun PsbtsForSendAmount?.inputsAcrossPriorities(): Set<BdkOutPoint> =
  this?.let { psbts ->
    EstimatedTransactionPriority.entries
      .mapNotNull { psbts[it] }
      .flatMapTo(mutableSetOf()) { psbt -> psbt.inputs.map { it.outpoint } }
  }.orEmpty()

private sealed interface CoinsSummaryState {
  data object Loading : CoinsSummaryState

  /** The rows show no amounts, and the customer can still choose coins and continue. */
  data object Failed : CoinsSummaryState

  /**
   * @property priority the arrival time the summary is for, which the choose-coins screen checks
   * the chosen coins against.
   * @property inputs the coins the send spends. Under automatic selection, the coins BDK picked.
   * @property automaticInputs the coins BDK picked, for the send to keep spending. Empty when the
   * customer chose coins, in the pre-built PSBT flow, and for a send-all.
   */
  data class Loaded(
    val priority: EstimatedTransactionPriority,
    val inputs: Set<BdkOutPoint>,
    val automaticInputs: Set<BdkTxIn>,
    val coinsIn: BitcoinMoney,
    val change: BitcoinMoney,
  ) : CoinsSummaryState
}
