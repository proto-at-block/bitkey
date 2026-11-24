package build.wallet.bitcoin.transactions

import app.cash.turbine.test
import build.wallet.account.AccountServiceFake
import build.wallet.analytics.events.EventTrackerMock
import build.wallet.analytics.events.TrackedAction
import build.wallet.analytics.v1.Action.ACTION_APP_WALLET_FUNDED
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Incoming
import build.wallet.bitcoin.keys.DescriptorPublicKeyMock
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Outgoing
import build.wallet.bitcoin.wallet.WatchingWallet
import build.wallet.bitcoin.wallet.WatchingWalletMock
import build.wallet.bitkey.hardware.HwSpendingPublicKey
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.LiteAccountMock
import build.wallet.bitkey.keybox.PrivateWalletKeyboxMock
import build.wallet.bitkey.keybox.SoftwareKeybox
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.bitkey.spending.SpendingKeysetMock
import build.wallet.coroutines.turbine.awaitNoEvents
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.flags.WalletFundedBackfillFeatureFlag
import build.wallet.keybox.wallet.KeysetWalletProvider
import build.wallet.money.BitcoinMoney
import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.worker.BackgroundStrategy
import build.wallet.worker.RunStrategy
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeGreaterThanOrEqualTo
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds

class WalletFundedBackfillWorkerImplTests : FunSpec({
  val accountService = AccountServiceFake()
  val keysetWalletProvider = KeysetWalletProviderFake()
  val eventTracker = EventTrackerMock(turbines::create)
  val featureFlag = WalletFundedBackfillFeatureFlag(FeatureFlagDaoFake())
  val keyValueStoreFactory = KeyValueStoreFactoryFake()

  val worker = WalletFundedBackfillWorkerImpl(
    accountService = accountService,
    keysetWalletProvider = keysetWalletProvider,
    eventTracker = eventTracker,
    featureFlag = featureFlag,
    keyValueStoreFactory = keyValueStoreFactory
  )

  val firstDepositAt = Instant.parse("2026-07-20T23:30:00Z")
  val firstDeposit = BitcoinTransactionMock(
    txid = "first-deposit",
    total = BitcoinMoney.sats(10_000),
    transactionType = Incoming,
    confirmationTime = firstDepositAt
  )
  val laterDeposit = BitcoinTransactionMock(
    txid = "later-deposit",
    total = BitcoinMoney.sats(20_000),
    transactionType = Incoming,
    confirmationTime = Instant.parse("2026-08-02T12:00:00Z")
  )
  val earlierSend = BitcoinTransactionMock(
    txid = "earlier-send",
    total = BitcoinMoney.sats(5_000),
    transactionType = Outgoing,
    confirmationTime = Instant.parse("2026-07-01T12:00:00Z")
  )
  val pendingDeposit = BitcoinTransactionMock(
    txid = "pending-deposit",
    total = BitcoinMoney.sats(1_000),
    transactionType = Incoming,
    confirmationTime = null
  )
  val depositBeforeGap = BitcoinTransactionMock(
    txid = "deposit-before-gap",
    total = BitcoinMoney.sats(10_000),
    transactionType = Incoming,
    confirmationTime = Instant.parse("2026-07-12T23:59:00Z")
  )
  // Sweep into the active keyset during the gap, after the first deposit on the old keyset
  val recoverySweep = BitcoinTransactionMock(
    txid = "recovery-sweep",
    total = BitcoinMoney.sats(9_000),
    transactionType = Incoming,
    confirmationTime = Instant.parse("2026-08-10T08:00:00Z")
  )

  // Funds first arrived on SpendingKeysetMock, then were swept to the active PrivateSpendingKeysetMock
  val recoveredAccount = FullAccountMock.copy(keybox = PrivateWalletKeyboxMock)

  beforeTest {
    accountService.reset()
    keysetWalletProvider.reset()
    keyValueStoreFactory.clear()
    featureFlag.setFlagValue(BooleanFlag(true))
    accountService.setActiveAccount(FullAccountMock)
  }

  test("waits for the foreground instead of dropping a run") {
    worker.runStrategy.map { it.backgroundStrategy }.toSet()
      .shouldBe(setOf(BackgroundStrategy.Wait))
  }

  test("re-runs when a full account becomes active") {
    worker.runStrategy.shouldContain(
      RunStrategy.OnEvent(
        observer = worker.fullAccountActivated,
        backgroundStrategy = BackgroundStrategy.Wait
      )
    )

    accountService.reset()
    worker.fullAccountActivated.test {
      accountService.setActiveAccount(LiteAccountMock)
      expectNoEvents()

      accountService.setActiveAccount(FullAccountMock)
      awaitItem().shouldBe(FullAccountMock.accountId)
    }
  }

  test("re-sends wallet funded at the earliest confirmed deposit, once") {
    keysetWalletProvider.transactions[SpendingKeysetMock.localId] =
      listOf(pendingDeposit, laterDeposit, earlierSend, firstDeposit)

    worker.executeWork()

    eventTracker.eventCalls.awaitItem().shouldBeFundedAt(firstDepositAt)

    worker.executeWork()
    eventTracker.eventCalls.awaitNoEvents(timeout = 10.milliseconds)
    keysetWalletProvider.syncedKeysets.shouldBe(listOf(SpendingKeysetMock.localId))
  }

  test("uses the first deposit on an inactive keyset, not the recovery sweep") {
    accountService.setActiveAccount(recoveredAccount)
    keysetWalletProvider.transactions[SpendingKeysetMock.localId] = listOf(firstDeposit)
    keysetWalletProvider.transactions[PrivateSpendingKeysetMock.localId] = listOf(recoverySweep)

    worker.executeWork()

    eventTracker.eventCalls.awaitItem().shouldBeFundedAt(firstDepositAt)
    keysetWalletProvider.syncedKeysets.shouldContainExactlyInAnyOrder(
      SpendingKeysetMock.localId,
      PrivateSpendingKeysetMock.localId
    )
  }

  test("sends nothing when the first deposit was on hardware that has since been replaced") {
    val replacedHardwareKeyset = SpendingKeysetMock.copy(
      hardwareKey = HwSpendingPublicKey(
        DescriptorPublicKeyMock(identifier = "replaced-hardware-dpub", fingerprint = "a1b2c3d4")
      )
    )
    accountService.setActiveAccount(
      recoveredAccount.copy(
        keybox = PrivateWalletKeyboxMock.copy(
          keysets = listOf(replacedHardwareKeyset, PrivateSpendingKeysetMock)
        )
      )
    )
    keysetWalletProvider.transactions[SpendingKeysetMock.localId] = listOf(firstDeposit)
    keysetWalletProvider.transactions[PrivateSpendingKeysetMock.localId] = listOf(recoverySweep)

    worker.executeWork()
    eventTracker.eventCalls.awaitNoEvents(timeout = 10.milliseconds)

    // It won't change, so it isn't checked again.
    keysetWalletProvider.syncedKeysets.clear()
    worker.executeWork()
    keysetWalletProvider.syncedKeysets.shouldBe(emptyList())
  }

  test("only checks the active keyset when the keybox's keyset list is incomplete") {
    accountService.setActiveAccount(
      recoveredAccount.copy(keybox = PrivateWalletKeyboxMock.copy(canUseKeyboxKeysets = false))
    )
    keysetWalletProvider.transactions[SpendingKeysetMock.localId] = listOf(firstDeposit)
    keysetWalletProvider.transactions[PrivateSpendingKeysetMock.localId] = listOf(recoverySweep)

    worker.executeWork()

    val sweptAt = recoverySweep.confirmationTime().shouldNotBeNull()
    eventTracker.eventCalls.awaitItem().shouldBeFundedAt(sweptAt)
    keysetWalletProvider.syncedKeysets.shouldBe(listOf(PrivateSpendingKeysetMock.localId))
  }

  test("sends nothing when the first deposit was outside the gap, and doesn't check again") {
    keysetWalletProvider.transactions[SpendingKeysetMock.localId] =
      listOf(depositBeforeGap, firstDeposit)

    worker.executeWork()
    worker.executeWork()

    eventTracker.eventCalls.awaitNoEvents(timeout = 10.milliseconds)
    keysetWalletProvider.syncedKeysets.shouldBe(listOf(SpendingKeysetMock.localId))
  }

  test("does nothing when the flag is disabled") {
    featureFlag.setFlagValue(BooleanFlag(false))
    keysetWalletProvider.transactions[SpendingKeysetMock.localId] = listOf(firstDeposit)

    worker.executeWork()

    eventTracker.eventCalls.awaitNoEvents(timeout = 10.milliseconds)
    keysetWalletProvider.syncedKeysets.shouldBe(emptyList())
  }

  test("does nothing for lite accounts") {
    accountService.setActiveAccount(LiteAccountMock)

    worker.executeWork()

    eventTracker.eventCalls.awaitNoEvents(timeout = 10.milliseconds)
  }

  test("sends nothing for unfunded wallets and checks again on the next run") {
    keysetWalletProvider.transactions[SpendingKeysetMock.localId] = listOf(pendingDeposit)

    worker.executeWork()
    eventTracker.eventCalls.awaitNoEvents(timeout = 10.milliseconds)

    keysetWalletProvider.transactions[SpendingKeysetMock.localId] = listOf(firstDeposit)
    worker.executeWork()

    eventTracker.eventCalls.awaitItem().shouldBeFundedAt(firstDepositAt)
  }

  test("throws without marking sent when a wallet can't be loaded, so the worker retries") {
    keysetWalletProvider.transactions[SpendingKeysetMock.localId] = listOf(firstDeposit)
    keysetWalletProvider.walletError = Error("offline")

    shouldThrow<Error> { worker.executeWork() }
    eventTracker.eventCalls.awaitNoEvents(timeout = 10.milliseconds)

    keysetWalletProvider.walletError = null
    worker.executeWork()
    eventTracker.eventCalls.awaitItem().action.shouldBe(ACTION_APP_WALLET_FUNDED)
  }
})

private class KeysetWalletProviderFake : KeysetWalletProvider {
  val transactions = mutableMapOf<String, List<BitcoinTransaction>>()
  val syncedKeysets = mutableListOf<String>()
  var walletError: Error? = null

  override suspend fun getWatchingWallet(
    keyset: SpendingKeyset,
  ): Result<WatchingWallet, Throwable> {
    walletError?.let { return Err(it) }
    syncedKeysets += keyset.localId
    return Ok(WatchingWalletMock(mockTransactions = transactions[keyset.localId].orEmpty()))
  }

  override suspend fun getWatchingWallet(
    softwareKeybox: SoftwareKeybox,
  ): Result<WatchingWallet, Throwable> = error("Not used by the backfill worker")

  fun reset() {
    transactions.clear()
    syncedKeysets.clear()
    walletError = null
  }
}

/** The worker shifts the funded time forward by up to two days. */
private fun TrackedAction.shouldBeFundedAt(firstFundedAt: Instant) {
  action.shouldBe(ACTION_APP_WALLET_FUNDED)
  val eventTime = eventTime.shouldNotBeNull()
  eventTime.shouldBeGreaterThanOrEqualTo(firstFundedAt)
  eventTime.shouldBeLessThan(firstFundedAt + 2.days)
}
