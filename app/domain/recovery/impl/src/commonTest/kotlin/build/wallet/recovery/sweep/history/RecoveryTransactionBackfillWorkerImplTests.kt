package build.wallet.recovery.sweep.history

import build.wallet.account.AccountServiceFake
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Incoming
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Outgoing
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitcoin.transactions.BitcoinTransactionMock
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.TransactionsActivityServiceFake
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.SweepPerCoinFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.money.BitcoinMoney
import build.wallet.testing.shouldBeOk
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.milliseconds

class RecoveryTransactionBackfillWorkerImplTests : FunSpec({
  val activeKeyset = FullAccountMock.keybox.activeSpendingKeyset
  val activeKeysetId = activeKeyset.f8eSpendingKeyset.keysetId
  val confirmedAt = Instant.fromEpochSeconds(1_700_000_000)

  val flag = SweepPerCoinFeatureFlag(FeatureFlagDaoFake())
  val activityService = TransactionsActivityServiceFake()
  val walletService = BitcoinWalletServiceFake()
  val accountService = AccountServiceFake()
  val dao = RecoveryTransactionDaoFake()
  val activeWallet = SpendingWalletMock(turbines::create, identifier = activeKeyset.localId)

  val worker = RecoveryTransactionBackfillWorkerImpl(
    sweepPerCoinFeatureFlag = flag,
    transactionsActivityService = activityService,
    bitcoinWalletService = walletService,
    accountService = accountService,
    recoveryTransactionDao = dao,
    saveRetryDelay = 10.milliseconds
  )

  fun input(index: Int) =
    BdkTxIn(outpoint = BdkOutPoint("c".repeat(64), index.toUInt()), sequence = 0u, witness = emptyList())

  // One coin's sweep, as the old keyset and the keyset it paid each see it. Without a broadcast
  // time, the history uses the confirmation time.
  val sent = BitcoinTransactionMock(
    txid = "a".repeat(64),
    total = BitcoinMoney.sats(10_200),
    fee = BitcoinMoney.sats(200),
    transactionType = Outgoing,
    confirmationTime = confirmedAt,
    inputs = persistentListOf(input(0))
  ).copy(broadcastTime = null)
  val received = sent.copy(transactionType = Incoming)
  val sentElsewhere = BitcoinTransactionMock(
    txid = "b".repeat(64),
    total = BitcoinMoney.sats(5_000),
    fee = BitcoinMoney.sats(100),
    transactionType = Outgoing,
    confirmationTime = confirmedAt,
    inputs = persistentListOf(input(1))
  )

  // A sweep from before the flag, a private wallet migration or a W3 upgrade: every coin of the
  // keyset in one transaction.
  val sentAllCoins = BitcoinTransactionMock(
    txid = "d".repeat(64),
    total = BitcoinMoney.sats(30_300),
    fee = BitcoinMoney.sats(300),
    transactionType = Outgoing,
    confirmationTime = confirmedAt,
    inputs = persistentListOf(input(2), input(3), input(4))
  )
  val receivedAllCoins = sentAllCoins.copy(transactionType = Incoming)

  fun recovered(
    source: String,
    destination: String,
  ) = RecoveryTransaction(
    txid = BitcoinTransactionId(sent.id),
    sourceKeysetId = source,
    destinationKeysetId = destination,
    amountSats = 10_000UL,
    feeSats = 200UL,
    broadcastAt = confirmedAt,
    reason = null
  )

  beforeTest {
    flag.reset()
    activityService.reset()
    walletService.reset()
    accountService.reset()
    dao.reset()
    activeWallet.reset()
    accountService.setActiveAccount(FullAccountMock)
    walletService.spendingWallet.value = activeWallet
  }

  test("an inactive keyset's transaction the active keyset received is a recovery transaction") {
    recoveryTransactions(
      inactiveKeysetTransactions = mapOf("old" to listOf(sent, sentElsewhere)),
      activeKeysetTransactions = mapOf(activeKeysetId to listOf(received))
    ).shouldContainExactly(recovered(source = "old", destination = activeKeysetId))
  }

  test("an inactive keyset's transaction another inactive keyset received is a recovery transaction") {
    recoveryTransactions(
      inactiveKeysetTransactions = mapOf("oldest" to listOf(sent), "old" to listOf(received)),
      activeKeysetTransactions = emptyMap()
    ).shouldContainExactly(recovered(source = "oldest", destination = "old"))
  }

  test("a transaction none of the account's other keysets received isn't a recovery transaction") {
    recoveryTransactions(
      inactiveKeysetTransactions = mapOf("old" to listOf(sent)),
      activeKeysetTransactions = mapOf(activeKeysetId to emptyList())
    ).shouldBeEmpty()
  }

  test("a transaction that moved several coins, like a migration or an upgrade, isn't one") {
    recoveryTransactions(
      inactiveKeysetTransactions = mapOf("old" to listOf(sentAllCoins)),
      activeKeysetTransactions = mapOf(activeKeysetId to listOf(receivedAllCoins))
    ).shouldBeEmpty()
  }

  test("with the flag on, a recovery's transactions are rebuilt from the chain after a restore") {
    flag.setFlagValue(true)
    activeWallet.transactionsFlow.value = listOf(received, receivedAllCoins)
    activityService.inactiveKeysetTransactions.value = mapOf("old" to listOf(sent, sentAllCoins))

    createBackgroundScope().launch { worker.executeWork() }

    dao.transactions().first { it.value.isNotEmpty() }.shouldBeOk()
      .shouldContainExactly(recovered(source = "old", destination = activeKeysetId))
  }

  test("a transaction the runner saved at broadcast keeps its row") {
    val saved = recovered(source = "old", destination = activeKeysetId)
      .copy(
        broadcastAt = Instant.fromEpochSeconds(1_699_999_000),
        reason = RecoveryTransactionReason.RECOVERY
      )
    dao.save(listOf(saved))
    flag.setFlagValue(true)
    activeWallet.transactionsFlow.value = listOf(received)
    activityService.inactiveKeysetTransactions.value = mapOf("old" to listOf(sent))

    createBackgroundScope().launch { worker.executeWork() }

    dao.saveCalls.first { it == 2 }
    dao.transactions.shouldContainExactly(saved)
  }

  test("until the active keyset's wallet loads, the previous wallet's transactions aren't its") {
    flag.setFlagValue(true)
    // The previous keyset's wallet received the old keyset's coin; the account already has a new
    // active keyset. Another keyset pair gives the worker something to save.
    val previousWallet = SpendingWalletMock(turbines::create, identifier = "previous-keyset-local-id")
    previousWallet.transactionsFlow.value = listOf(received)
    walletService.spendingWallet.value = previousWallet
    val sentBetweenOldKeysets = sentElsewhere.copy(transactionType = Outgoing)
    activityService.inactiveKeysetTransactions.value = mapOf(
      "old" to listOf(sent),
      "oldest" to listOf(sentBetweenOldKeysets),
      "older" to listOf(sentBetweenOldKeysets.copy(transactionType = Incoming))
    )

    createBackgroundScope().launch { worker.executeWork() }

    dao.transactions().first { it.value.isNotEmpty() }.shouldBeOk()
      .map { it.txid.value }.shouldContainExactly(sentElsewhere.id)
  }

  test("a failed save is saved again, though the chain doesn't change") {
    dao.failingSaves = 2
    flag.setFlagValue(true)
    activeWallet.transactionsFlow.value = listOf(received)
    activityService.inactiveKeysetTransactions.value = mapOf("old" to listOf(sent))

    createBackgroundScope().launch { worker.executeWork() }

    dao.transactions().first { it.value.isNotEmpty() }.shouldBeOk()
      .shouldContainExactly(recovered(source = "old", destination = activeKeysetId))
    dao.saveCalls.value.shouldBe(3)
  }

  test("turning the flag off stops retrying a failed save") {
    dao.failingSaves = Int.MAX_VALUE
    flag.setFlagValue(true)
    activeWallet.transactionsFlow.value = listOf(received)
    activityService.inactiveKeysetTransactions.value = mapOf("old" to listOf(sent))

    createBackgroundScope().launch { worker.executeWork() }
    dao.saveCalls.first { it >= 2 }

    flag.setFlagValue(false)
    activityService.inactiveKeysetTransactions.subscriptionCount.first { it == 0 }
    dao.failingSaves = 0
    // Longer than the next two retries would wait, so a retry would have saved by now.
    delay(200.milliseconds)

    dao.transactions.shouldBeEmpty()
  }

  test("with the flag off, the chain isn't read and nothing is saved") {
    flag.setFlagValue(true)
    activeWallet.transactionsFlow.value = listOf(received)
    activityService.inactiveKeysetTransactions.value = emptyMap()

    createBackgroundScope().launch { worker.executeWork() }
    activityService.inactiveKeysetTransactions.subscriptionCount.first { it == 1 }

    flag.setFlagValue(false)
    activityService.inactiveKeysetTransactions.subscriptionCount.first { it == 0 }
    activityService.inactiveKeysetTransactions.value = mapOf("old" to listOf(sent))

    dao.saveCalls.value.shouldBe(0)
    dao.transactions.shouldBeEmpty()
  }
})
