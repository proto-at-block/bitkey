package build.wallet.bitcoin.wallet

import build.wallet.LoadableValue
import build.wallet.bdk.bindings.BdkScript
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.transactions.BitcoinTransaction
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.Psbt
import com.github.michaelbull.result.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.time.Duration

/**
 * Represents a watching bitcoin wallet. Created using public descriptor.
 *
 * Provides APIs to sync the wallet, generate new deposit addresses, get the current balance and
 * the transaction history, create (unsigned) psbts.
 *
 * Instances of this interfaces can be created using [WatchingWalletProvider].
 */
@Suppress("TooManyFunctions")
interface WatchingWallet {
  /**
   * The identifier of the wallet. Unique to descriptor associated with the wallet. Does not expose
   * any sensitive information. Used for purposes of managing the wallet -
   */
  val identifier: String

  /**
   * Network type of this wallet (bitcoin, signet, etc).
   */
  val networkType: BitcoinNetworkType

  /**
   * Initializes the balance and transactions, updating them from [InitialLoading] to [LoadedValue].
   */
  suspend fun initializeBalanceAndTransactions()

  /**
   * On demand request to sync wallet (balance, transactions, etc).
   */
  suspend fun sync(): Result<Unit, Error>

  /**
   * Like [sync], but with BDK2 it also checks a wider window of addresses this install has not
   * revealed, to find payments to addresses handed out elsewhere (legacy BDK, the phone an account
   * was restored from, another device on the same keys). Costs a few more Electrum requests, so use
   * it on launch and when the app returns to the foreground rather than on every periodic sync.
   * Otherwise identical to [sync].
   */
  suspend fun syncWithWideLookahead(): Result<Unit, Error> = sync()

  /**
   * Syncs the wallet and rediscovers every used address, not only the ones this wallet revealed.
   *
   * Use this when someone else may have handed out addresses for these descriptors, such as the
   * benefactor's wallet during an inheritance claim, or an old keyset whose addresses were handed
   * out before it went inactive. With BDK2, [sync] only checks revealed addresses, so it can miss
   * funds on them.
   *
   * With BDK2, a request made while another full scan of the same wallet is running waits for that
   * scan instead of starting its own. That scan can miss a payment made after it started and before
   * this request; the next full scan finds it.
   */
  suspend fun fullScan(): Result<Unit, Error>

  /**
   * Launches a non-blocking coroutine to call [sync] for the wallet every [interval].
   */
  fun launchPeriodicSync(
    scope: CoroutineScope,
    interval: Duration,
  ): Job

  /**
   * Generates a new address for the wallet.
   */
  suspend fun getNewAddress(): Result<BitcoinAddress, Error>

  /**
   * Generates a new address for the wallet, returning both the address and its derivation index.
   */
  suspend fun getNewAddressInfo(): Result<BitcoinAddressInfo, Error>

  /**
   * Returns the address at a specific index without incrementing the wallet's internal counter.
   * This is useful when you need to generate an address at a known index.
   */
  suspend fun peekAddress(index: UInt): Result<BitcoinAddress, Error>

  /**
   * Reveals the address at a specific index and persists any wallet state changes if needed.
   */
  suspend fun revealAddress(index: UInt): Result<BitcoinAddress, Error>

  /**
   * Returns the last unused address of the wallet.
   */
  suspend fun getLastUnusedAddress(): Result<BitcoinAddress, Error>

  /**
   * Checks if the given address belongs to the [WatchingWallet]
   */
  suspend fun isMine(address: BitcoinAddress): Result<Boolean, Error>

  /**
   * Checks if the scriptPubKey belongs to the [WatchingWallet]
   */
  suspend fun isMine(scriptPubKey: BdkScript): Result<Boolean, Error>

  /**
   * Emits the current balance of the wallet. The balance is pulled after every sync.
   *
   * At first emits [LoadableValue.InitialLoading] and then [LoadableValue.LoadedValue] after
   * every successful [sync].
   */
  fun balance(): Flow<BitcoinBalance>

  /**
   * Emits the current lost of transactions of the wallet. The balance is pulled after every sync.
   *
   * At first emits [LoadableValue.InitialLoading] and then [LoadableValue.LoadedValue] after
   * every successful [sync].
   */
  fun transactions(): Flow<List<BitcoinTransaction>>

  /**
   * Emits current list of unspent transaction outputs. It is pulled after every sync.
   *
   * At first emits [LoadableValue.InitialLoading] and then [LoadableValue.LoadedValue] after
   * every successful [sync].
   */
  fun unspentOutputs(): Flow<List<BdkUtxo>>

  /**
   * Emits the status of any first wallet data sync required before showing wallet data.
   */
  fun initialSyncStatus(): Flow<WalletInitialSyncStatus> =
    flowOf(WalletInitialSyncStatus.NotRequired)

  /**
   * Creates a PSBT using utxos from this wallet.
   *
   * Note: Does not actually sign the PSBT using this wallet.
   *
   * @param recipientAddress The address to send the funds to.
   * @param amount the amount to send - either exact or drain.
   * @param feePolicy the fee policy to use.
   * @param coinSelectionStrategy the coin selection strategy to use for psbt construction
   */
  suspend fun createPsbt(
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    feePolicy: FeePolicy,
    coinSelectionStrategy: CoinSelectionStrategy = CoinSelectionStrategy.Default,
  ): Result<Psbt, Throwable>
}
