package build.wallet.recovery.sweep.round

import app.cash.turbine.Turbine
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionMock
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.BroadcastDetail
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.factor.PhysicalFactor
import build.wallet.bitkey.keybox.KeyboxMock
import build.wallet.bitkey.spending.SpendingKeysetMock
import build.wallet.db.DbError
import build.wallet.f8e.mobilepay.ActiveKeysetChangedError
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClientMock
import build.wallet.f8e.mobilepay.SignTransactionsResult
import build.wallet.keybox.wallet.AppSpendingWalletProviderMock
import build.wallet.money.BitcoinMoney
import build.wallet.recovery.sweep.SweepContext
import build.wallet.recovery.sweep.SweepGeneratorMock
import build.wallet.recovery.sweep.SweepPsbt
import build.wallet.recovery.sweep.SweepSignaturePlan
import build.wallet.recovery.sweep.history.RecoveryTransaction
import build.wallet.recovery.sweep.history.RecoveryTransactionDaoFake
import build.wallet.recovery.sweep.history.RecoveryTransactionReason
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import build.wallet.time.ClockFake
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import kotlinx.datetime.Instant

class SweepRoundRunnerImplTests : FunSpec({
  val sourceKeyset = SpendingKeysetMock.copy(
    localId = "lost-keyset",
    f8eSpendingKeyset = SpendingKeysetMock.f8eSpendingKeyset.copy(keysetId = "lost-keyset-server-id")
  )
  val keybox = KeyboxMock.copy(keysets = listOf(KeyboxMock.activeSpendingKeyset, sourceKeyset))

  val dao = KillableSweepRoundDaoFake(SweepRoundDaoFake())
  val history = RecoveryTransactionDaoFake()
  val generator = SweepGeneratorMock()
  val serverClient = MobilePaySigningF8eClientMock { Turbine() }
  val spendingWallet = SpendingWalletMock({ Turbine() })
  val walletService = BitcoinWalletServiceFake()
  // Broadcasting is a step the app can stop at, before the network sees the transaction.
  val stoppableWalletService = object : BitcoinWalletService by walletService {
    override suspend fun broadcast(
      psbt: Psbt,
      estimatedTransactionPriority: EstimatedTransactionPriority,
    ): Result<BroadcastDetail, Error> {
      if (!dao.step("broadcast")) return Err(Error("killed before the broadcast"))
      return walletService.broadcast(psbt, estimatedTransactionPriority)
    }
  }
  val clock = ClockFake()

  /** A runner as a freshly launched app has it, with nothing in memory from an earlier run. */
  fun newRunner() =
    SweepRoundRunnerImpl(
      sweepRoundDao = dao,
      recoveryTransactionDao = history,
      sweepGenerator = generator,
      mobilePaySigningF8eClient = serverClient,
      appSpendingWalletProvider = AppSpendingWalletProviderMock(spendingWallet),
      bitcoinWalletService = stoppableWalletService,
      clock = clock
    )
  val runner = newRunner()

  // The chain, as the generator scans it: coins stay unspent until a test says otherwise, like a
  // lagging Electrum server.
  val unspent = mutableListOf<BdkOutPoint>()
  var generation = 0
  var nextAddressIndex = 0u

  /** Pages the server was sent, as PSBT base64s. */
  val serverPages = mutableListOf<List<String>>()

  /** How the server answers each PSBT. Signs by default. */
  var serverAnswer: (Psbt) -> SignTransactionsResult = { psbt ->
    SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
  }

  fun coin(index: Int) = BdkOutPoint(txid = "coin-$index", vout = 0u)

  fun sweepPsbt(
    coin: BdkOutPoint,
    pinned: BitcoinAddressInfo?,
  ): SweepPsbt {
    val address = pinned ?: BitcoinAddressInfo(BitcoinAddress("bc1qnew$nextAddressIndex"), nextAddressIndex++)
    return SweepPsbt(
      psbt = PsbtMock.copy(
        id = "${coin.txid} plan $generation",
        base64 = "${coin.txid} plan $generation",
        inputs = setOf(BdkTxIn(coin, sequence = 0u, witness = emptyList()))
      ),
      signaturePlan = SweepSignaturePlan.AppAndServer,
      sourceKeyset = sourceKeyset,
      destinationAddress = address.address.address,
      destinationAddressIndex = address.index,
      feeRate = FeeRate(1f)
    )
  }

  fun broadcastBase64s() = walletService.broadcastedPsbts.value.map { it.base64 }

  suspend fun savedTransactions() = dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().flatMap { it.transactions }

  suspend fun run() = runner.runSweep(keybox, SweepContext.InactiveWallet)

  fun resetWorld() {
    dao.fake.reset()
    history.reset()
    dao.killNextSetBroadcast = false
    dao.resetSteps()
    generator.reset()
    serverClient.reset()
    spendingWallet.reset()
    walletService.reset()
    clock.reset()
    unspent.clear()
    generation = 0
    nextAddressIndex = 0u
    serverPages.clear()
    serverAnswer = { psbt ->
      SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
    }

    generator.sourceKeysetsResult = Ok(listOf(sourceKeyset))
    generator.onGenerateSweep = { excluded, pinned ->
      generation++
      Ok(unspent.filter { it !in excluded }.map { sweepPsbt(it, pinned[it]) })
    }
    serverClient.onSignTransactions = { psbts ->
      // The app can stop before the server sees the page.
      if (dao.step("signTransactions")) {
        serverPages += psbts.map { it.base64 }
        Ok(psbts.map(serverAnswer))
      } else {
        Err(Error("killed before the server answered"))
      }
    }
  }

  beforeTest { resetWorld() }

  /** Shows [coins] as spent by confirmed transactions of the active wallet. */
  fun confirm(vararg coins: BdkOutPoint) {
    walletService.transactionsData.value = TransactionsDataMock.copy(
      transactions = coins.map { coin ->
        BitcoinTransactionMock(
          txid = "${coin.txid} sweep",
          total = BitcoinMoney.sats(10_000),
          confirmationTime = Instant.fromEpochSeconds(1_700_000_000),
          inputs = listOf(BdkTxIn(coin, sequence = 0u, witness = emptyList())).toImmutableList()
        )
      }.toImmutableList()
    )
  }

  test("saves every coin of a pass as one round, and signs it in pages of 10") {
    unspent += (0 until 25).map(::coin)

    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
      .broadcastTxids.shouldHaveSize(25)

    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().map { it.transactions.size }.shouldContainExactly(25)
    serverPages.map { it.size }.shouldContainExactly(10, 10, 5)
    broadcastBase64s().shouldHaveSize(25)
    // The second scan still shows every coin unspent, like a lagging server, and each is left out.
    generator.generateSweepCalls.last().first.shouldBe(unspent.toSet())
    runner.progress.value.shouldBe(
      SweepProgress(roundsBroadcast = 1, coinsBroadcast = 25, coinsWaitingToConfirm = 25, coinsInRound = 0)
    )
  }

  test("stopped at any step of a run, the next run finishes the sweep, and no coin is ever signed or sent two ways") {
    val coins = (0 until 12).map(::coin)
    val rejected = coin(3)
    fun startSweep() {
      resetWorld()
      unspent += coins
      serverAnswer = { psbt ->
        if (psbt.base64.startsWith("${rejected.txid} ")) {
          SignTransactionsResult.Rejected("SANCTIONED_ADDRESS")
        } else {
          SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
        }
      }
    }

    // A run with nothing stopping it: the round is saved, two pages each go to the server and are
    // saved, the rejection is saved as superseded, and 11 transactions are broadcast and saved.
    startSweep()
    newRunner().runSweep(keybox, SweepContext.InactiveWallet).shouldBeOk()
    val stepsInARun = dao.steps
    stepsInARun.shouldBe(1 + 2 * 2 + 1 + 11 * 2)

    (1..stepsInARun).forEach { stopAt ->
      startSweep()
      dao.resetSteps(killAt = stopAt)
      newRunner().runSweep(keybox, SweepContext.InactiveWallet).isErr.shouldBeTrue()
      val stoppedAt = dao.killedAt.shouldNotBeNull()
      dao.resetSteps()

      withClue("stopped at step $stopAt, $stoppedAt") {
        val relaunched = newRunner()
        val outcome = relaunched.runSweep(keybox, SweepContext.InactiveWallet)
          .shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()

        outcome.coinsNotMoved.map { it.outPoint }.shouldContainExactly(rejected.toWalletUtxoOutPoint())
        val broadcastByCoin = broadcastBase64s().groupBy { it.substringBefore(" plan") }
        broadcastByCoin.keys.shouldContainExactlyInAnyOrder((coins - rejected).map { it.txid })
        broadcastByCoin.values.forEach { it.distinct().shouldHaveSize(1) }
        serverPages.flatten()
          .filterNot { it.startsWith("${rejected.txid} ") }
          .groupBy { it.substringBefore(" plan") }
          .values.forEach { it.distinct().shouldHaveSize(1) }
        // Stopping before the round is saved reveals a new address per coin on the next run.
        // Nothing was sent to the old ones. Anywhere else, each coin keeps its one address.
        if (stoppedAt != "saveRound") nextAddressIndex.shouldBe(coins.size.toUInt())
        relaunched.progress.value?.coinsWaitingToConfirm.shouldBe(coins.size - 1)
      }
    }
  }

  test("killed after the first page of a round: the next run sends the rest as saved, and reveals no new address") {
    unspent += (0 until 15).map(::coin)
    dao.killNextSetBroadcast = true
    run().shouldBeErrOfType<DbError>()
    serverPages.shouldHaveSize(1)

    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()

    nextAddressIndex.shouldBe(15u)
    generation.shouldBe(2)
    // The first page was signed before the kill, so only the other 5 go to the server.
    serverPages.map { it.size }.shouldContainExactly(10, 5)
    savedTransactions().map { it.broadcastAt }.shouldContainExactly(List(15) { clock.now })
  }

  test("killed between broadcast and saving it: the saved PSBT is broadcast again, and the network already has it") {
    unspent += coin(0)
    dao.killNextSetBroadcast = true
    run().shouldBeErrOfType<DbError>()
    val firstBroadcast = broadcastBase64s().single()

    walletService.broadcastError = Error("sendrawtransaction RPC error: txn-already-in-mempool")
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
      .broadcastTxids.shouldContainExactly("coin-0 plan 1")

    broadcastBase64s().shouldContainExactly(firstBroadcast, firstBroadcast)
    serverPages.shouldHaveSize(1)
    generation.shouldBe(2)
    generator.generateSweepCalls.last().first.shouldContainExactly(coin(0))
    savedTransactions().single().broadcastAt.shouldBe(clock.now)
  }

  test("each broadcast transaction is saved to the recovery history, which outlives the rounds") {
    unspent += listOf(coin(0), coin(1))
    run().shouldBeOk()

    history.transactions.shouldContainExactly(
      savedTransactions().map { tx ->
        RecoveryTransaction(
          txid = tx.txid,
          sourceKeysetId = "lost-keyset-server-id",
          destinationKeysetId = keybox.activeSpendingKeyset.f8eSpendingKeyset.keysetId,
          amountSats = tx.amountSats,
          feeSats = tx.feeSats,
          broadcastAt = clock.now,
          reason = RecoveryTransactionReason.PROMPT
        )
      }
    )

    unspent.clear()
    confirm(coin(0), coin(1))
    run().shouldBeOk()

    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldBeEmpty()
    history.transactions.shouldHaveSize(2)
  }

  test("a recovery's transactions are saved with why they were sent") {
    unspent += coin(0)
    runner.runSweep(keybox, SweepContext.Recovery(PhysicalFactor.App)).shouldBeOk()

    history.transactions.single().reason.shouldBe(RecoveryTransactionReason.RECOVERY)
  }

  test("killed between broadcast and saving it: the history has the transaction once") {
    unspent += coin(0)
    dao.killNextSetBroadcast = true
    run().shouldBeErrOfType<DbError>()
    history.transactions.single().txid.shouldBe(savedTransactions().single().txid)

    walletService.broadcastError = Error("sendrawtransaction RPC error: txn-already-in-mempool")
    run().shouldBeOk()

    history.transactions.single().txid.shouldBe(savedTransactions().single().txid)
  }

  test("a transaction that isn't broadcast isn't saved to the recovery history") {
    unspent += coin(0)
    walletService.broadcastError = Error("sendrawtransaction RPC error: bad-txns-inputs-missingorspent")
    run()

    history.transactions.shouldBeEmpty()
  }

  test("killed before the server answered: the same saved PSBT goes back to the server, and no new one is built") {
    unspent += coin(0)
    serverClient.onSignTransactions = { psbts ->
      serverPages += psbts.map { it.base64 }
      Err(Error("timed out"))
    }
    run().shouldBeErrOfType<Error>()

    serverClient.onSignTransactions = { psbts ->
      serverPages += psbts.map { it.base64 }
      Ok(psbts.map(serverAnswer))
    }
    run().shouldBeOk()

    serverPages.shouldHaveSize(2)
    serverPages[1].shouldBe(serverPages[0])
    broadcastBase64s().shouldContainExactly("${serverPages[0].single()} server-signed")
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldHaveSize(1)
  }

  test("a transaction the server didn't process fails the run, however often, and goes back as the same PSBT") {
    unspent += listOf(coin(0), coin(1))
    serverAnswer = { psbt ->
      if (psbt.base64.startsWith("coin-1")) {
        SignTransactionsResult.NotProcessed
      } else {
        SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
      }
    }

    runner.hasUnfinishedRounds().shouldBeOk().shouldBe(false)
    run().shouldBeErrOfType<Error>()
    run().shouldBeErrOfType<Error>()
    runner.hasUnfinishedRounds().shouldBeOk().shouldBe(true)

    serverAnswer = { psbt -> SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed")) }
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
      .broadcastTxids.shouldContainExactly("coin-1 plan 1")
    runner.hasUnfinishedRounds().shouldBeOk().shouldBe(false)

    serverPages.drop(1).shouldContainExactly(listOf(serverPages[0][1]), listOf(serverPages[0][1]))
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldHaveSize(1)
  }

  test("a coin the server rejects is left out for the rest of the run, the others move, and the run lists it") {
    unspent += listOf(coin(0), coin(1), coin(2))
    serverAnswer = { psbt ->
      if (psbt.base64.startsWith("coin-1 ")) {
        SignTransactionsResult.Rejected("SANCTIONED_ADDRESS")
      } else {
        SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
      }
    }

    val outcome = run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()

    outcome.broadcastTxids.shouldContainExactlyInAnyOrder("coin-0 plan 1", "coin-2 plan 1")
    outcome.coinsNotMoved.shouldContainExactly(
      SweepCoinNotMoved(coin(1).toWalletUtxoOutPoint(), "SANCTIONED_ADDRESS")
    )
    generator.generateSweepCalls.last().first.shouldContainExactlyInAnyOrder(coin(0), coin(1), coin(2))
    serverPages.shouldHaveSize(1)
  }

  test("nothing about a rejection is saved: the next run sends the coin to the server again, to the same address") {
    unspent += listOf(coin(0), coin(1))
    serverAnswer = { psbt ->
      if (psbt.base64.startsWith("coin-1 ")) {
        SignTransactionsResult.Rejected("SANCTIONED_ADDRESS")
      } else {
        SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
      }
    }
    run().shouldBeOk()

    serverAnswer = { psbt -> SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed")) }
    val outcome = run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()

    outcome.coinsNotMoved.shouldBeEmpty()
    outcome.broadcastTxids.shouldContainExactly("coin-1 plan 3")
    serverPages.last().single().shouldStartWith("coin-1 plan 3 ")
    val coin1 = savedTransactions().filter { it.outPoint == coin(1).toWalletUtxoOutPoint() }
    coin1.map { it.destinationAddress }.distinct().shouldHaveSize(1)
  }

  // Rows are indexed 0 until n in each round, so a rejected first, middle or only row must not
  // break retention.
  listOf(
    Triple("the only coin", 1, 0),
    Triple("the first coin", 3, 0),
    Triple("the middle coin", 3, 1)
  ).forEach { (which, coinCount, rejectedIndex) ->
    test("a round whose rejected coin is $which keeps its address until that coin moves too") {
      val rejectedCoin = coin(rejectedIndex)
      val coins = (0 until coinCount).map(::coin)
      unspent += coins
      serverAnswer = { psbt ->
        if (psbt.base64.startsWith("${rejectedCoin.txid} ")) {
          SignTransactionsResult.Rejected("SANCTIONED_ADDRESS")
        } else {
          SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
        }
      }
      run().shouldBeOk()

      // Every other coin confirms, and the server rejects the coin again on the next run.
      val moved = coins - rejectedCoin
      unspent.removeAll(moved)
      confirm(*moved.toTypedArray())
      run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
        .coinsNotMoved.map { it.outPoint }
        .shouldContainExactly(rejectedCoin.toWalletUtxoOutPoint())
      dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldNotBeEmpty()

      // The server signs it on the run after, to the address its first transaction revealed.
      serverAnswer = { psbt -> SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed")) }
      run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>().coinsNotMoved.shouldBeEmpty()
      savedTransactions().filter { it.outPoint == rejectedCoin.toWalletUtxoOutPoint() }
        .map { it.destinationAddress }.distinct().shouldHaveSize(1)
      nextAddressIndex.shouldBe(coinCount.toUInt())

      unspent.remove(rejectedCoin)
      confirm(*coins.toTypedArray())
      run().shouldBeOk()
      dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldBeEmpty()
    }
  }

  test("a coin rejected on every run is sent again each time to its one address, and nothing else is held up") {
    unspent += listOf(coin(0), coin(1))
    serverAnswer = { psbt ->
      if (psbt.base64.startsWith("coin-1 ")) {
        SignTransactionsResult.Rejected("SANCTIONED_ADDRESS")
      } else {
        SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
      }
    }
    run().shouldBeOk()
    unspent.remove(coin(0))
    confirm(coin(0))

    repeat(3) {
      run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
        .coinsNotMoved.shouldContainExactly(SweepCoinNotMoved(coin(1).toWalletUtxoOutPoint(), "SANCTIONED_ADDRESS"))
      runner.progress.value?.coinsWaitingToConfirm.shouldBe(0)
    }

    // The first run and three retries each sent the coin once, all paying the one address it
    // revealed first.
    serverPages.flatten().count { it.startsWith("coin-1 ") }.shouldBe(4)
    savedTransactions().filter { it.outPoint == coin(1).toWalletUtxoOutPoint() }
      .map { it.destinationAddress }.distinct().shouldHaveSize(1)
    nextAddressIndex.shouldBe(2u)

    // A coin that arrives later is planned and moved as usual.
    unspent += coin(2)
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
      .broadcastTxids.single().shouldStartWith("coin-2 ")
  }

  test("a rejected coin that a confirmed transaction spends another way is never sent to the server again") {
    unspent += listOf(coin(0), coin(1))
    serverAnswer = { psbt ->
      if (psbt.base64.startsWith("coin-1 ")) {
        SignTransactionsResult.Rejected("SANCTIONED_ADDRESS")
      } else {
        SignTransactionsResult.Signed(psbt.id, psbt.copy(base64 = "${psbt.base64} server-signed"))
      }
    }
    run().shouldBeOk()

    // The rejected coin moves another way and confirms, while coin(0) keeps the round waiting.
    unspent.remove(coin(1))
    confirm(coin(1))
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>().coinsNotMoved.shouldBeEmpty()
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldHaveSize(1)
    serverPages.shouldHaveSize(1)

    unspent.remove(coin(0))
    confirm(coin(0), coin(1))
    run().shouldBeOk()
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldBeEmpty()
    serverPages.shouldHaveSize(1)
  }

  test("a rejected coin doesn't count as waiting to confirm") {
    unspent += coin(0)
    serverAnswer = { SignTransactionsResult.Rejected("SANCTIONED_ADDRESS") }
    run().shouldBeOk()

    runner.progress.value?.coinsWaitingToConfirm.shouldBe(0)
  }

  listOf(
    "sendrawtransaction RPC error: min relay fee not met",
    "sendrawtransaction RPC error: txn-mempool-conflict",
    "the transaction was rejected by network rules"
  ).forEach { refusal ->
    test("a transaction a node refuses is superseded and planned again to the same address: $refusal") {
      unspent += coin(0)
      var broadcasts = 0
      walletService.onBroadcast = { if (++broadcasts == 1) Error(refusal) else null }

      run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
        .broadcastTxids.shouldContainExactly("coin-0 plan 2")

      val (refused, replacement) = savedTransactions()
      refused.supersededAt.shouldBe(clock.now)
      refused.broadcastAt.shouldBe(null)
      replacement.destinationAddress.shouldBe(refused.destinationAddress)
      replacement.destinationAddressIndex.shouldBe(refused.destinationAddressIndex)
      nextAddressIndex.shouldBe(1u)
      val (refusedBroadcast, replacementBroadcast) = broadcastBase64s().shouldHaveSize(2)
      refusedBroadcast.shouldStartWith(refused.unsignedPsbt)
      replacementBroadcast.shouldStartWith(replacement.unsignedPsbt)
    }
  }

  test("a coin a node keeps refusing is left out for the rest of the run, and the next run tries it again") {
    unspent += listOf(coin(0), coin(1))
    walletService.onBroadcast = { psbt ->
      if (psbt.base64.startsWith("coin-0")) Error("sendrawtransaction RPC error: min relay fee not met") else null
    }

    val outcome = run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
    outcome.broadcastTxids.shouldContainExactly("coin-1 plan 1")
    outcome.coinsNotMoved.shouldContainExactly(
      SweepCoinNotMoved(coin(0).toWalletUtxoOutPoint(), "REFUSED_BY_NODE")
    )
    // Planned once more after the first refusal, then left out.
    generator.generateSweepCalls.size.shouldBe(3)

    walletService.onBroadcast = { null }
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
      .coinsNotMoved.shouldBeEmpty()
    val coin0 = savedTransactions().filter { it.outPoint == coin(0).toWalletUtxoOutPoint() }
    coin0.map { it.destinationAddress }.toSet().shouldHaveSize(1)
    coin0.last().broadcastAt.shouldBe(clock.now)
  }

  test("an ambiguous broadcast failure fails the run, and the next run broadcasts the same transaction") {
    unspent += coin(0)
    walletService.broadcastError = Error("connection reset")
    run().shouldBeErrOfType<Error>()

    walletService.broadcastError = null
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()

    val (first, second) = broadcastBase64s().shouldHaveSize(2)
    second.shouldBe(first)
    serverPages.shouldHaveSize(1)
    savedTransactions().shouldHaveSize(1)
  }

  // Same-address property: the first attempt may have gone out before it failed, so the
  // replacement must pay the address the first one pays. Whichever confirms, the coin lands in the
  // same place. Don't "fix" this by giving the replacement a new address.
  test("a refusal after an ambiguous broadcast plans the coin again to the same address, so either transaction is safe") {
    unspent += coin(0)
    walletService.broadcastError = Error("connection reset")
    run().shouldBeErrOfType<Error>()

    var broadcasts = 0
    walletService.broadcastError = null
    walletService.onBroadcast = { if (++broadcasts == 1) Error("sendrawtransaction RPC error: insufficient fee") else null }
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()

    val (refused, replacement) = savedTransactions()
    refused.supersededAt.shouldBe(clock.now)
    replacement.destinationAddress.shouldBe(refused.destinationAddress)
    replacement.destinationAddressIndex.shouldBe(refused.destinationAddressIndex)
    nextAddressIndex.shouldBe(1u)
  }

  test("a refusal after an ambiguous broadcast whose spend the scan already sees stays waiting to confirm") {
    unspent += coin(0)
    walletService.broadcastError = Error("connection reset")
    run().shouldBeErrOfType<Error>()

    // The first attempt went out, so the scan sees its coin as spent and nothing is planned again.
    unspent.clear()
    walletService.broadcastError = Error("sendrawtransaction RPC error: insufficient fee")
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()

    savedTransactions().single().supersededAt.shouldBe(clock.now)
    runner.progress.value?.coinsWaitingToConfirm.shouldBe(1)
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldHaveSize(1)

    confirm(coin(0))
    run().shouldBeOk()
    runner.progress.value?.coinsWaitingToConfirm.shouldBe(0)
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldBeEmpty()
  }

  test("a broadcast whose coin is already spent isn't saved as broadcast, and the run goes on") {
    unspent += listOf(coin(0), coin(1))
    dao.killNextSetBroadcast = true
    run().shouldBeErrOfType<DbError>()

    walletService.broadcastError = Error("bad-txns-inputs-missingorspent")
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>().broadcastTxids.shouldBeEmpty()

    savedTransactions().map { it.broadcastAt }.shouldContainExactly(null, null)
    generator.generateSweepCalls.last().first.shouldContainExactlyInAnyOrder(coin(0), coin(1))
    // An earlier broadcast of these may be what spent them, so they wait until a spend confirms.
    runner.progress.value?.coinsWaitingToConfirm.shouldBe(2)
    confirm(coin(0))
    run().shouldBeOk()
    runner.progress.value?.coinsWaitingToConfirm.shouldBe(1)
  }

  test("a broadcast whose outputs the node already has counts as broadcast") {
    unspent += coin(0)
    dao.killNextSetBroadcast = true
    run().shouldBeErrOfType<DbError>()

    walletService.broadcastError = Error("sendrawtransaction RPC error: Transaction outputs already in utxo set")
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
      .broadcastTxids.shouldContainExactly("coin-0 plan 1")
    savedTransactions().single().broadcastAt.shouldBe(clock.now)
  }

  test("a broadcast coin counts as waiting to confirm until a confirmed transaction spends it") {
    unspent += listOf(coin(0), coin(1))
    run().shouldBeOk()
    runner.progress.value?.coinsWaitingToConfirm.shouldBe(2)

    confirm(coin(0))
    run().shouldBeOk()
    runner.progress.value?.coinsWaitingToConfirm.shouldBe(1)
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldHaveSize(1)
  }

  test("a PSBT that isn't one per coin fails the run instead of crashing it, and nothing is saved") {
    unspent += listOf(coin(0), coin(1))
    generator.onGenerateSweep = { _, _ ->
      val merged = sweepPsbt(coin(0), null)
      Ok(
        listOf(
          merged.copy(
            psbt = merged.psbt.copy(inputs = unspent.map { BdkTxIn(it, sequence = 0u, witness = emptyList()) }.toSet()),
            feeRate = null,
            destinationAddressIndex = null
          )
        )
      )
    }

    run().shouldBeErrOfType<Error>()

    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldBeEmpty()
    serverPages.shouldBeEmpty()
  }

  test("a saved transaction whose source keyset is gone is superseded, so it doesn't fail every run") {
    unspent += coin(0)
    serverClient.onSignTransactions = { Err(Error("timed out")) }
    run().shouldBeErrOfType<Error>()

    // The keyset is gone, so the generator finds no coins on it either.
    generator.sourceKeysetsResult = Ok(emptyList())
    unspent.clear()
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()

    savedTransactions().single().supersededAt.shouldBe(clock.now)
    broadcastBase64s().shouldBeEmpty()
  }

  test("a second run waits for the first, so they don't plan the same coins") {
    unspent += coin(0)
    val serverCanAnswer = CompletableDeferred<Unit>()
    serverClient.onSignTransactions = { psbts ->
      serverPages += psbts.map { it.base64 }
      serverCanAnswer.await()
      Ok(psbts.map(serverAnswer))
    }

    coroutineScope {
      val first = async { run() }
      val second = async { run() }
      repeat(10) { yield() }
      serverCanAnswer.complete(Unit)
      first.await().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
      second.await().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
    }

    serverPages.shouldHaveSize(1)
    savedTransactions().shouldHaveSize(1)
  }

  test("the active keyset changes mid-run: rounds that broadcast nothing are dropped") {
    unspent += coin(0)
    run().shouldBeOk()
    unspent += (1 until 16).map(::coin)
    serverClient.onSignTransactions = { Err(ActiveKeysetChangedError) }

    run().shouldBeOk().shouldBe(SweepRunOutcome.DestinationChanged)

    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().map { it.roundNumber }.shouldContainExactly(1)
  }

  test("saved rounds with transactions left to send that pay another keyset are deleted, and the sweep stops") {
    unspent += coin(0)
    serverAnswer = { SignTransactionsResult.NotProcessed }
    run().shouldBeErrOfType<Error>()

    runner.runSweep(
      keybox.copy(activeSpendingKeyset = sourceKeyset),
      SweepContext.InactiveWallet
    ).shouldBeOk().shouldBe(SweepRunOutcome.DestinationChanged)

    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldBeEmpty()
  }

  test("a finished sweep's rounds that pay another keyset are deleted, and a later recovery's sweep runs") {
    unspent += coin(0)
    run().shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
    // Its transaction hasn't confirmed, so the round is still saved.
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldHaveSize(1)

    // The chain sees coin 0 spent, and another coin arrives. A second recovery pays a new keyset.
    unspent.clear()
    unspent += coin(1)
    val newKeyset = keybox.activeSpendingKeyset.copy(
      localId = "second-recovery",
      f8eSpendingKeyset =
        keybox.activeSpendingKeyset.f8eSpendingKeyset.copy(keysetId = "second-recovery")
    )
    runner.runSweep(
      keybox.copy(activeSpendingKeyset = newKeyset, keysets = keybox.keysets + newKeyset),
      SweepContext.InactiveWallet
    ).shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
      .broadcastTxids.shouldContainExactly("coin-1 plan 3")

    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().map { it.destinationKeysetId }
      .shouldContainExactly("second-recovery")
  }

  test("killed between broadcast and saving it, then another keyset: one run stops, and the next sweeps") {
    unspent += coin(0)
    dao.killNextSetBroadcast = true
    run().shouldBeErrOfType<DbError>()
    val other = keybox.copy(activeSpendingKeyset = sourceKeyset)

    // The broadcast wasn't saved, so the round looks unfinished.
    runner.runSweep(other, SweepContext.InactiveWallet)
      .shouldBeOk().shouldBe(SweepRunOutcome.DestinationChanged)
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldBeEmpty()

    // The chain sees coin 0 spent by the broadcast.
    unspent.clear()
    runner.runSweep(other, SweepContext.InactiveWallet)
      .shouldBeOk().shouldBeInstanceOf<SweepRunOutcome.Complete>()
  }

  test("the rounds are deleted once nothing is left to plan and every coin is spent by a confirmed transaction") {
    unspent += listOf(coin(0), coin(1))
    run().shouldBeOk()
    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldHaveSize(1)

    unspent.clear()
    confirm(coin(0), coin(1))
    run().shouldBeOk()

    dao.getRounds(RECOVERY_SWEEP_ID).shouldBeOk().shouldBeEmpty()
  }
})
