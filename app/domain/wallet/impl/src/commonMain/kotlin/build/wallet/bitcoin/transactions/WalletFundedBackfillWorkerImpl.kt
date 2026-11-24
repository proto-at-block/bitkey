package build.wallet.bitcoin.transactions

import build.wallet.account.AccountService
import build.wallet.account.getAccountOrNull
import build.wallet.analytics.events.EventTracker
import build.wallet.analytics.v1.Action.ACTION_APP_WALLET_FUNDED
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Incoming
import build.wallet.bitkey.account.FullAccount
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.WalletFundedBackfillFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.keybox.wallet.KeysetWalletProvider
import build.wallet.logging.logInfo
import build.wallet.store.KeyValueStoreFactory
import build.wallet.worker.BackgroundStrategy
import build.wallet.worker.RetryStrategy
import build.wallet.worker.RunStrategy
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getOrThrow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import kotlin.random.Random
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@BitkeyInject(AppScope::class)
class WalletFundedBackfillWorkerImpl(
  private val accountService: AccountService,
  private val keysetWalletProvider: KeysetWalletProvider,
  private val eventTracker: EventTracker,
  private val featureFlag: WalletFundedBackfillFeatureFlag,
  private val keyValueStoreFactory: KeyValueStoreFactory,
) : WalletFundedBackfillWorker {
  /**
   * Emits when a full account becomes active, such as after onboarding or a cloud recovery
   * finishes, which can happen after the startup run found no account.
   */
  internal val fullAccountActivated: Flow<FullAccountId> = accountService.activeAccount()
    .map { (it as? FullAccount)?.accountId }
    .filterNotNull()
    .distinctUntilChanged()

  // Each trigger fires once, so wait for the foreground rather than drop a run in the background.
  override val runStrategy: Set<RunStrategy> = setOf(
    RunStrategy.Startup(backgroundStrategy = BackgroundStrategy.Wait),
    // The flag holds its default until remote flags sync, so re-run when it changes.
    RunStrategy.OnEvent(
      observer = featureFlag.flagValue(),
      backgroundStrategy = BackgroundStrategy.Wait
    ),
    RunStrategy.OnEvent(
      observer = fullAccountActivated,
      backgroundStrategy = BackgroundStrategy.Wait
    )
  )

  // Startup, the flag and the account each trigger a run on launch; only one may send.
  private val mutex = Mutex()

  override val retryStrategy: RetryStrategy = RetryStrategy.Always(
    delay = 1.minutes,
    retries = 3
  )

  override suspend fun executeWork() = mutex.withLock { backfill() }

  private suspend fun backfill() {
    if (!featureFlag.isEnabled()) return

    val account = accountService.getAccountOrNull<FullAccount>().get() ?: return
    val sentKey = sentKey(account.accountId.serverId)
    val store = keyValueStoreFactory.getOrCreate(STORE_NAME)
    if (store.getBoolean(sentKey, defaultValue = false)) return

    // After a recovery or migration the first deposit is on an inactive keyset, and the active
    // keyset's earliest incoming transaction is the sweep. Older keyboxes may not list every
    // keyset; for those, the active keyset is the best available.
    val keysets = if (account.keybox.canUseKeyboxKeysets) {
      account.keybox.keysets
    } else {
      listOf(account.keybox.activeSpendingKeyset)
    }
    val firstDeposit = keysets
      .mapNotNull { keyset -> earliestConfirmedIncoming(keyset)?.let { keyset to it } }
      .minByOrNull { (_, confirmedAt) -> confirmedAt }

    if (firstDeposit == null) {
      // Don't mark it done, so a sync that came back empty is checked again on the next run.
      logInfo { "Wallet not funded, skipping wallet funded backfill" }
      return
    }
    val (depositKeyset, firstFundedAt) = firstDeposit

    // The event carries the serial of the hardware paired now. If the first deposit was on
    // hardware that has since been replaced, that's a different unit, so don't send.
    val onCurrentHardware = depositKeyset.hardwareKey.key.origin.fingerprint ==
      account.keybox.activeSpendingKeyset.hardwareKey.key.origin.fingerprint
    // Outside the gap the original event reached analytics, so there's nothing to re-send.
    val inGap = firstFundedAt >= GAP_START && firstFundedAt < GAP_END

    if (!onCurrentHardware) {
      logInfo { "First deposit was on replaced hardware, skipping wallet funded backfill" }
    } else if (inGap) {
      // Shift the time forward by up to two days so it can't be matched to the deposit's
      // transaction. Forward only, so it never comes before the deposit.
      val jitter = Random.nextLong(MAX_JITTER.inWholeSeconds).seconds
      eventTracker.track(action = ACTION_APP_WALLET_FUNDED, eventTime = firstFundedAt + jitter)
    }
    store.putBoolean(sentKey, value = true)
  }

  /** Syncs a watching wallet for [keyset]. Throws on failure so the worker retries. */
  private suspend fun earliestConfirmedIncoming(keyset: SpendingKeyset): Instant? {
    val wallet = keysetWalletProvider.getWatchingWallet(keyset).getOrThrow()
    wallet.sync().getOrThrow()
    return wallet.transactions().first()
      .filter { it.transactionType == Incoming }
      .mapNotNull { it.confirmationTime() }
      .minOrNull()
  }

  private fun sentKey(accountId: String) = "sent-$accountId"

  private companion object {
    const val STORE_NAME = "WalletFundedBackfill"

    /** Analytics events from Jul 13 through Aug 13 2026 UTC are missing. */
    val GAP_START = Instant.parse("2026-07-13T00:00:00Z")
    val GAP_END = Instant.parse("2026-08-14T00:00:00Z")

    val MAX_JITTER = 2.days
  }
}
