package build.wallet.bitcoin.fees

import bitkey.datadog.DatadogRumMonitorFake
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.*
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.ktor.result.HttpError
import build.wallet.logging.LogLevel
import build.wallet.logging.LogWriterMock
import build.wallet.logging.Logger
import build.wallet.money.BitcoinMoney
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.unwrap
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain

class BitcoinTransactionFeeEstimatorImplTests : FunSpec({
  val bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock()
  val spendingWallet = SpendingWalletMock(turbines::create)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val datadogRumMonitor = DatadogRumMonitorFake(turbines::create)
  val logWriter = LogWriterMock()
  val estimator =
    BitcoinTransactionFeeEstimatorImpl(
      bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
      bitcoinWalletService = bitcoinWalletService,
      datadogRumMonitor = datadogRumMonitor
    )

  beforeTest {
    logWriter.clear()
    Logger.configure(
      tag = "Test",
      minimumLogLevel = LogLevel.Verbose,
      logWriters = listOf(logWriter)
    )
    bitcoinFeeRateEstimator.reset()
    spendingWallet.reset()
    bitcoinWalletService.reset()
    bitcoinWalletService.spendingWallet.value = spendingWallet
  }

  test("estimator returns a filled map of fees") {
    spendingWallet.createPsbtResult =
      Ok(
        PsbtMock.copy(
          fee = Fee(BitcoinMoney.sats(200)),
          vsize = 2000,
          numOfInputs = 1,
          amountSats = 100UL
        )
      )

    val fees =
      estimator.getFeesForTransaction(
        priorities = EstimatedTransactionPriority.entries,
        account = FullAccountMock,
        recipientAddress = BitcoinAddress(address = ""),
        amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.zero())
      ).unwrap()

    // *Note* vsize is hardcoded to be 2000
    // Fee rates are fastest -> 3, thirty mins -> 2, sixty mins -> 1
    // We assume a total size of 2000 + 253 for a weight of (3 * 2000) + 2253 = 8253
    // This gives us a vsize of 2064, and each fee is this value times the fee rate

    fees.size.shouldBe(3)
    fees[FASTEST].shouldBe(Fee(amount = BitcoinMoney.sats(6192)))
    fees[THIRTY_MINUTES].shouldBe(Fee(amount = BitcoinMoney.sats(4128)))
    fees[SIXTY_MINUTES].shouldBe(Fee(amount = BitcoinMoney.sats(2064)))
  }

  test("estimator rounds fee amount up when fee rate produces fractional sats") {
    spendingWallet.createPsbtResult =
      Ok(
        PsbtMock.copy(
          fee = Fee(BitcoinMoney.sats(200)),
          vsize = 2000,
          numOfInputs = 1,
          amountSats = 100UL
        )
      )
    bitcoinFeeRateEstimator.getEstimatedFeeRateResult =
      Ok(
        FeeRatesByPriority(
          fastestFeeRate = FeeRate(1.1f),
          halfHourFeeRate = FeeRate(2.0f),
          hourFeeRate = FeeRate(1.0f)
        )
      )

    val fees =
      estimator.getFeesForTransaction(
        priorities = listOf(FASTEST),
        account = FullAccountMock,
        recipientAddress = BitcoinAddress(address = ""),
        amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.zero())
      ).unwrap()

    // vsize = 2064, so 1.1 sats/vbyte should be 2270.4 sats and round up to 2271.
    fees[FASTEST].shouldBe(Fee(amount = BitcoinMoney.sats(2271)))
  }

  test("estimator propagates fee rate estimator errors") {
    bitcoinFeeRateEstimator.getEstimatedFeeRateResult = Err(HttpError.NetworkError(Throwable()))
    val result =
      estimator.getFeesForTransaction(
        priorities = EstimatedTransactionPriority.entries,
        account = FullAccountMock,
        recipientAddress = BitcoinAddress(address = ""),
        amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.zero())
      )
    result.shouldBeErrOfType<BitcoinTransactionFeeEstimator.FeeEstimationError.CannotGetFeesError>()
      .isConnectivityError.shouldBeTrue()
  }

  test("estimator lets BDK choose inputs when no UTXOs are manually selected") {
    estimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.zero())
    ).unwrap()

    spendingWallet.lastCreatePsbtCoinSelectionStrategy.shouldBe(CoinSelectionStrategy.Default)
  }

  test("estimator spends the preselected inputs when sizing an automatic selection") {
    val shown = setOf(
      BdkTxIn(outpoint = BdkOutPoint("a", 0u), sequence = 0u, witness = emptyList()),
      BdkTxIn(outpoint = BdkOutPoint("b", 1u), sequence = 0u, witness = emptyList())
    )
    spendingWallet.createPsbtResult =
      Ok(PsbtMock.copy(fee = Fee(BitcoinMoney.sats(200)), vsize = 2000, numOfInputs = 2))

    val fees = estimator.getFeesForTransaction(
      priorities = listOf(SIXTY_MINUTES),
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      preselectedInputs = shown
    ).unwrap()

    spendingWallet.lastCreatePsbtCoinSelectionStrategy
      .shouldBe(CoinSelectionStrategy.Preselected(shown))
    // Total size is 2000 + 2 * 253 = 2506, for a weight of (3 * 2000) + 2506 = 8506 and a vsize of
    // 2127 at the 60-minute rate of 1 sat/vB.
    fees[SIXTY_MINUTES].shouldBe(Fee(amount = BitcoinMoney.sats(2127)))
  }

  test("estimator builds a send-all manual selection at each priority") {
    val selectedOutPoints = setOf(
      BdkOutPoint(txid = "first", vout = 0u),
      BdkOutPoint(txid = "second", vout = 1u)
    )
    val drainPsbt = PsbtMock.copy(vsize = 2000, numOfInputs = 2, amountSats = 9_000UL)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.MinRelayRate] = Ok(drainPsbt)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(1.0f))] =
      Ok(drainPsbt.copy(fee = Fee(BitcoinMoney.sats(2_100))))
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(2.0f))] =
      Ok(drainPsbt.copy(fee = Fee(BitcoinMoney.sats(4_200))))
    // The drain output falls below dust at the fastest rate.
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(3.0f))] =
      Err(BdkError.OutputBelowDustLimit(cause = null, message = null))

    val fees =
      estimator.getFeesForTransaction(
        priorities = EstimatedTransactionPriority.entries,
        account = FullAccountMock,
        recipientAddress = BitcoinAddress(address = ""),
        amount = BitcoinTransactionSendAmount.SendAll,
        selectedOutPoints = selectedOutPoints
      ).unwrap()

    spendingWallet.lastCreatePsbtCoinSelectionStrategy
      .shouldBe(CoinSelectionStrategy.ManuallySelected(selectedOutPoints))
    fees.shouldBe(
      mapOf(
        SIXTY_MINUTES to Fee(amount = BitcoinMoney.sats(2_100)),
        THIRTY_MINUTES to Fee(amount = BitcoinMoney.sats(4_200))
      )
    )
  }

  val recipientOutput = BdkTxOut(value = 10_000u, scriptPubkey = BdkScriptMock(listOf(1u)))
  val changeOutput = BdkTxOut(value = 400u, scriptPubkey = BdkScriptMock(listOf(2u)))
  val minRelayPsbt = PsbtMock.copy(
    fee = Fee(BitcoinMoney.sats(200)),
    vsize = 2000,
    numOfInputs = 1,
    amountSats = 10_000UL,
    outputs = setOf(recipientOutput, changeOutput)
  )

  test("estimator uses the built fee for each priority of a manual selection") {
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.MinRelayRate] = Ok(minRelayPsbt)
    // Change survives at 1 and 2 sat/vB but falls below dust at 3 sat/vB.
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(1.0f))] =
      Ok(minRelayPsbt.copy(fee = Fee(BitcoinMoney.sats(2_050))))
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(2.0f))] =
      Ok(minRelayPsbt.copy(fee = Fee(BitcoinMoney.sats(4_100))))
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(3.0f))] =
      Ok(minRelayPsbt.copy(fee = Fee(BitcoinMoney.sats(6_400)), outputs = setOf(recipientOutput)))

    val fees = estimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    ).unwrap()

    // The vsize estimates would be 2064, 4128, and 6192. The built fees are what the send pays.
    fees[SIXTY_MINUTES].shouldBe(Fee(amount = BitcoinMoney.sats(2_050)))
    fees[THIRTY_MINUTES].shouldBe(Fee(amount = BitcoinMoney.sats(4_100)))
    fees[FASTEST].shouldBe(Fee(amount = BitcoinMoney.sats(6_400)))
  }

  test("estimator uses a built fee below the estimate when change disappears at a priority") {
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.MinRelayRate] = Ok(minRelayPsbt)
    // Without its change output the transaction is smaller, so the whole remainder is less than
    // the vsize estimate, which still counts the change output.
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(3.0f))] =
      Ok(minRelayPsbt.copy(fee = Fee(BitcoinMoney.sats(5_500)), outputs = setOf(recipientOutput)))

    val fees = estimator.getFeesForTransaction(
      priorities = listOf(FASTEST),
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    ).unwrap()

    fees[FASTEST].shouldBe(Fee(amount = BitcoinMoney.sats(5_500)))
  }

  test("estimator uses the built fee when a manual selection has no change at any priority") {
    val noChangePsbt = minRelayPsbt.copy(outputs = setOf(recipientOutput))
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.MinRelayRate] = Ok(noChangePsbt)
    // The selected input's whole remainder goes to the miner at every rate.
    listOf(1.0f, 2.0f, 3.0f).forEach { rate ->
      spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(rate))] =
        Ok(noChangePsbt.copy(fee = Fee(BitcoinMoney.sats(5_000))))
    }

    val fees = estimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    ).unwrap()

    fees.values.toSet().shouldBe(setOf(Fee(amount = BitcoinMoney.sats(5_000))))
  }

  test("estimator builds a manual selection at sub-minimum relay rates") {
    bitcoinFeeRateEstimator.getEstimatedFeeRateResult =
      Ok(
        FeeRatesByPriority(
          fastestFeeRate = FeeRate(0.5f),
          halfHourFeeRate = FeeRate(0.3f),
          hourFeeRate = FeeRate(0.1f)
        )
      )
    // The selection can't fund 1 sat/vB, but can fund every provider rate.
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.MinRelayRate] =
      Err(BdkError.InsufficientFunds(cause = null, message = null))
    listOf(0.1f to 21, 0.3f to 63, 0.5f to 105).forEach { (rate, fee) ->
      spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(rate))] =
        Ok(minRelayPsbt.copy(fee = Fee(BitcoinMoney.sats(fee))))
    }

    val fees = estimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    ).unwrap()

    fees.shouldBe(
      mapOf(
        SIXTY_MINUTES to Fee(amount = BitcoinMoney.sats(21)),
        THIRTY_MINUTES to Fee(amount = BitcoinMoney.sats(63)),
        FASTEST to Fee(amount = BitcoinMoney.sats(105))
      )
    )
  }

  test("estimator omits priorities the selection cannot fund") {
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.MinRelayRate] = Ok(minRelayPsbt)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(1.0f))] = Ok(minRelayPsbt)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(2.0f))] = Ok(minRelayPsbt)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(3.0f))] =
      Err(BdkError.InsufficientFunds(cause = null, message = null))

    val fees = estimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    ).unwrap()

    fees.keys.shouldBe(setOf(SIXTY_MINUTES, THIRTY_MINUTES))
  }

  test("estimator omits faster priorities once a slower one cannot be built") {
    // The send flow only builds the fastest tier after the 30-minute one succeeds.
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(1.0f))] = Ok(minRelayPsbt)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(2.0f))] =
      Err(BdkError.InsufficientFunds(cause = null, message = null))
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(3.0f))] = Ok(minRelayPsbt)

    val fees = estimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    ).unwrap()

    fees.keys.shouldBe(setOf(SIXTY_MINUTES))
  }

  test("estimator fails when the 60-minute priority cannot be built, even if faster ones can") {
    // Out-of-order rates, for example after a fallback for one priority.
    bitcoinFeeRateEstimator.getEstimatedFeeRateResult =
      Ok(
        FeeRatesByPriority(
          fastestFeeRate = FeeRate(0.1f),
          halfHourFeeRate = FeeRate(0.2f),
          hourFeeRate = FeeRate(1.0f)
        )
      )
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(1.0f))] =
      Err(BdkError.InsufficientFunds(cause = null, message = null))
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(0.2f))] = Ok(minRelayPsbt)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(0.1f))] = Ok(minRelayPsbt)

    estimator.getFeesForTransaction(
      priorities = listOf(FASTEST),
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    ).shouldBeErrOfType<FeeEstimationError.InsufficientFundsError>()

    datadogRumMonitor.addErrorCalls.awaitItem().shouldBe("Cannot create PSBT: InsufficientFunds")
  }

  test("estimator fails when the selection cannot fund any requested priority") {
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.MinRelayRate] = Ok(minRelayPsbt)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(3.0f))] =
      Err(BdkError.InsufficientFunds(cause = null, message = null))

    estimator.getFeesForTransaction(
      priorities = listOf(FASTEST),
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    ).shouldBeErrOfType<FeeEstimationError.InsufficientFundsError>()

    datadogRumMonitor.addErrorCalls.awaitItem().shouldBe("Cannot create PSBT: InsufficientFunds")
  }

  test("estimator does not build per-priority psbts without a manual selection") {
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.MinRelayRate] = Ok(minRelayPsbt)
    spendingWallet.createPsbtResultsByFeePolicy[FeePolicy.Rate(FeeRate(3.0f))] =
      Ok(minRelayPsbt.copy(fee = Fee(BitcoinMoney.sats(9_999)), outputs = setOf(recipientOutput)))

    val fees = estimator.getFeesForTransaction(
      priorities = listOf(FASTEST),
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(10_000))
    ).unwrap()

    fees[FASTEST].shouldBe(Fee(amount = BitcoinMoney.sats(6192)))
  }

  /**
   * Asserts nothing logged or returned for a failed estimate contains any of [sensitiveValues].
   */
  fun shouldNotLeak(
    error: FeeEstimationError?,
    rumMessage: String,
    vararg sensitiveValues: String,
  ) {
    val reported = logWriter.logs.flatMap { log ->
      listOfNotNull(log.message, log.throwable?.stackTraceToString())
    } + rumMessage + listOfNotNull(error?.message, error?.cause?.stackTraceToString())

    sensitiveValues.forEach { value ->
      reported.forEach { it.shouldNotContain(value) }
    }
  }

  val selectedTxid = "4a5e1e4baab89f3a32518a88c31bc87f618f76673e2cc77ab2127b7afdeda33b"

  test("insufficient manual selection reports only the error type") {
    spendingWallet.createPsbtResult = Err(
      BdkError.InsufficientFunds(
        cause = Error("Insufficient funds: 20000 sat available of 25000 sat needed"),
        message = "Insufficient funds: 20000 sat available of 25000 sat needed"
      )
    )

    val error = estimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(25_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = selectedTxid, vout = 0u))
    ).shouldBeErrOfType<FeeEstimationError.InsufficientFundsError>()

    val rumMessage = datadogRumMonitor.addErrorCalls.awaitItem() as String
    rumMessage.shouldBe("Cannot create PSBT: InsufficientFunds")
    logWriter.logs.map { it.message }.shouldBe(
      listOf(
        "Error creating psbt for fee estimation " +
          "(error_type=InsufficientFunds, manual_selection=true)"
      )
    )
    shouldNotLeak(error, rumMessage, "20000", "25000", selectedTxid)
  }

  test("unknown selected outpoint reports only the error type") {
    spendingWallet.createPsbtResult = Err(
      BdkError.Generic(
        cause = Error("Unknown UTXO: $selectedTxid:0"),
        message = "Unknown UTXO: $selectedTxid:0"
      )
    )

    val result = estimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = FullAccountMock,
      recipientAddress = BitcoinAddress(address = ""),
      amount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(25_000)),
      selectedOutPoints = setOf(BdkOutPoint(txid = selectedTxid, vout = 0u))
    )

    result.shouldBeErr(FeeEstimationError.CannotCreatePsbtError("Cannot create PSBT (Generic)"))
    val rumMessage = datadogRumMonitor.addErrorCalls.awaitItem() as String
    rumMessage.shouldBe("Cannot create PSBT: Generic")
    shouldNotLeak(
      result.shouldBeErrOfType<FeeEstimationError.CannotCreatePsbtError>(),
      rumMessage,
      selectedTxid
    )
  }
})
