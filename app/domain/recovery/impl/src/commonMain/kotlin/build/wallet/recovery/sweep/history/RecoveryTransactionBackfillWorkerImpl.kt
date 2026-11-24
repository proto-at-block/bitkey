@file:OptIn(ExperimentalCoroutinesApi::class)

package build.wallet.recovery.sweep.history

import build.wallet.account.AccountService
import build.wallet.activity.TransactionsActivityService
import build.wallet.bitcoin.transactions.BitcoinTransaction
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Incoming
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Outgoing
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitkey.account.FullAccount
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.SweepPerCoinFeatureFlag
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@BitkeyInject(AppScope::class)
class RecoveryTransactionBackfillWorkerImpl(
  private val sweepPerCoinFeatureFlag: SweepPerCoinFeatureFlag,
  private val transactionsActivityService: TransactionsActivityService,
  private val bitcoinWalletService: BitcoinWalletService,
  private val accountService: AccountService,
  private val recoveryTransactionDao: RecoveryTransactionDao,
  private val saveRetryDelay: Duration = 5.seconds,
) : RecoveryTransactionBackfillWorker {
  override suspend fun executeWork() {
    sweepPerCoinFeatureFlag.flagValue()
      .map { it.value }
      .distinctUntilChanged()
      .collectLatest { enabled ->
        // Turning the flag off cancels this, including a save waiting to be retried.
        if (enabled) recoveryTransactionsOnChain().collectLatest { save(it) }
      }
  }

  /**
   * Saving is insert-or-ignore, so the rows the runner saved at broadcast are kept. A failed save
   * is retried: the chain may not change again for a long time.
   */
  private suspend fun save(transactions: List<RecoveryTransaction>) {
    if (transactions.isEmpty()) return
    var retryDelay = saveRetryDelay
    while (recoveryTransactionDao.save(transactions).isErr) {
      delay(retryDelay)
      retryDelay = (retryDelay * 2).coerceAtMost(MAX_SAVE_RETRY_DELAY)
    }
  }

  private fun recoveryTransactionsOnChain(): Flow<List<RecoveryTransaction>> =
    combine(
      transactionsActivityService.inactiveKeysetTransactions.filterNotNull(),
      activeKeysetTransactions()
    ) { inactive, active -> recoveryTransactions(inactive, active) }
      .distinctUntilChanged()

  /**
   * The active keyset's f8e keyset id and its spending wallet's transactions, once a full account
   * is active. The wallet loads after the account changes, so until it's the active keyset's own,
   * its transactions are another keyset's and the active keyset has none.
   */
  private fun activeKeysetTransactions(): Flow<Map<String, List<BitcoinTransaction>>> =
    combine(
      accountService.activeAccount(),
      bitcoinWalletService.spendingWallet()
    ) { account, wallet ->
      val keyset = (account as? FullAccount)?.keybox?.activeSpendingKeyset
      // A keyset's spending wallet is named by its local id.
      if (keyset == null || wallet == null || wallet.identifier != keyset.localId) {
        null
      } else {
        keyset.f8eSpendingKeyset.keysetId to wallet
      }
    }.flatMapLatest { keysetWallet ->
      keysetWallet
        ?.let { (keysetId, wallet) -> wallet.transactions().map { mapOf(keysetId to it) } }
        ?: flowOf(emptyMap())
    }

  private companion object {
    val MAX_SAVE_RETRY_DELAY = 5.minutes
  }
}

/**
 * Pairs each transaction an inactive keyset sent with the keyset that received it. A sweep pays
 * all of a coin, less the fee, to the destination, so the sender's subtotal is what it received.
 *
 * Only transactions that spend one coin count. A recovery moves each coin in its own transaction,
 * while a sweep from before it, a private wallet migration or a W3 upgrade moved all of a keyset's
 * coins in one, and those stay out of the history. The chain doesn't say why a transaction was
 * sent, so the reason is null.
 */
internal fun recoveryTransactions(
  inactiveKeysetTransactions: Map<String, List<BitcoinTransaction>>,
  activeKeysetTransactions: Map<String, List<BitcoinTransaction>>,
): List<RecoveryTransaction> {
  val receivingKeyset = (inactiveKeysetTransactions + activeKeysetTransactions)
    .flatMap { (keysetId, transactions) ->
      transactions.filter { it.transactionType == Incoming }.map { it.id to keysetId }
    }
    .toMap()

  return inactiveKeysetTransactions.flatMap { (sourceKeysetId, transactions) ->
    transactions
      .filter { it.transactionType == Outgoing && it.inputs.size == 1 }
      .mapNotNull { tx ->
        val destinationKeysetId = receivingKeyset[tx.id]?.takeIf { it != sourceKeysetId }
          ?: return@mapNotNull null
        val broadcastAt = tx.broadcastTime ?: tx.confirmationTime() ?: return@mapNotNull null
        RecoveryTransaction(
          txid = BitcoinTransactionId(tx.id),
          sourceKeysetId = sourceKeysetId,
          destinationKeysetId = destinationKeysetId,
          amountSats = tx.subtotal.fractionalUnitValue.longValue().toULong(),
          feeSats = tx.fee?.fractionalUnitValue?.longValue()?.toULong() ?: 0UL,
          broadcastAt = broadcastAt,
          reason = null
        )
      }
  }
}
