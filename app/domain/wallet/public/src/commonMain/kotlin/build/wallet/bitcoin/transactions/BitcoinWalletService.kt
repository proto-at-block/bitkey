package build.wallet.bitcoin.transactions

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitcoin.wallet.WalletInitialSyncStatus
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/**
 * Domain service for working with the bitcoin wallet associated with the active account.
 */
interface BitcoinWalletService {
  /**
   * On demand request to sync wallet. Updated wallet balance and transactions will be emitted to
   * [transactionsData].
   */
  suspend fun sync(): Result<Unit, Error>

  /**
   * Like [sync], but also checks a wider window of addresses this install has not revealed. Use it
   * for user-initiated refreshes, where a customer is likely waiting on a payment. See
   * [build.wallet.bitcoin.wallet.WatchingWallet.syncWithWideLookahead].
   */
  suspend fun syncWithWideLookahead(): Result<Unit, Error> = sync()

  /**
   * The [SpendingWallet] for the current account. Only a Full Account has a spending wallet today.
   */
  fun spendingWallet(): StateFlow<SpendingWallet?>

  /**
   * Returns the latest [TransactionsData] associated with the logged in account. This will update
   * whenever:
   * - the balance changes
   * - the transactions change
   * - utxos change
   * - currency preference changes
   * - exchange rates change
   */
  fun transactionsData(): StateFlow<TransactionsData?>

  /**
   * Status for any first wallet data sync that should block showing Money Home.
   */
  fun initialSyncStatus(): StateFlow<WalletInitialSyncStatus>

  suspend fun broadcast(
    psbt: Psbt,
    estimatedTransactionPriority: EstimatedTransactionPriority,
  ): Result<BroadcastDetail, Error>

  /**
   * Create a PSBTs for the given send amount in all the [EstimatedTransactionPriority]s available.
   *
   * @param sendAmount - the amount to send
   * @param recipientAddress - the address to send to
   * @param selectedOutPoints - UTXOs the customer picked. When non-empty, every PSBT spends exactly
   * these UTXOs.
   * @return the PSBTs, or [InsufficientFundsForSendError] when the wallet, or the selected UTXOs,
   * can't fund even the slowest priority.
   */
  suspend fun createPsbtsForSendAmount(
    sendAmount: BitcoinTransactionSendAmount,
    recipientAddress: BitcoinAddress,
    selectedOutPoints: Set<BdkOutPoint> = emptySet(),
  ): Result<PsbtsForSendAmount, Error>
}

suspend fun BitcoinWalletService.getTransactionData(): TransactionsData =
  transactionsData().filterNotNull().first()

/**
 * The wallet, or the UTXOs the customer selected, can't fund a send at the slowest priority.
 */
class InsufficientFundsForSendError(message: String) : Error(message)
