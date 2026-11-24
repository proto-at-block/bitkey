@file:OptIn(ExperimentalCoroutinesApi::class)

package build.wallet.activity

import build.wallet.account.AccountService
import build.wallet.account.getAccount
import build.wallet.activity.Transaction.BitcoinWalletTransaction
import build.wallet.balance.utils.MockScenarioService
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.descriptor.BitcoinMultiSigDescriptorBuilder
import build.wallet.bitcoin.transactions.BitcoinTransaction
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.wallet.SpendingWalletV2Provider
import build.wallet.bitcoin.wallet.WatchingWallet
import build.wallet.bitcoin.wallet.WatchingWalletDescriptor
import build.wallet.bitcoin.wallet.WatchingWalletProvider
import build.wallet.bitcoin.wallet.watchingWalletIdentifier
import build.wallet.bitkey.account.Account
import build.wallet.bitkey.account.FullAccount
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.recovery.LegacyRemoteKeyset
import build.wallet.f8e.recovery.ListKeysetsF8eClient
import build.wallet.f8e.recovery.toSpendingKeysets
import build.wallet.feature.FeatureFlagService
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.feature.flags.ExpectedTransactionsPhase2FeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.logging.LogLevel.Warn
import build.wallet.logging.logFailure
import build.wallet.logging.logInfo
import build.wallet.logging.logNetworkFailure
import build.wallet.partnerships.PartnershipTransactionsService
import build.wallet.platform.random.UuidGenerator
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.andThen
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.map
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@BitkeyInject(AppScope::class)
class TransactionsActivityServiceImpl(
  private val expectedTransactionsPhase2FeatureFlag: ExpectedTransactionsPhase2FeatureFlag,
  private val bdk2FeatureFlag: Bdk2FeatureFlag,
  private val featureFlagService: FeatureFlagService,
  private val partnershipTransactionsService: PartnershipTransactionsService,
  private val bitcoinWalletService: BitcoinWalletService,
  private val accountService: AccountService,
  private val watchingWalletProvider: WatchingWalletProvider,
  private val spendingWalletV2Provider: SpendingWalletV2Provider,
  private val bitcoinMultiSigDescriptorBuilder: BitcoinMultiSigDescriptorBuilder,
  private val listKeysetsF8eClient: ListKeysetsF8eClient,
  appScope: CoroutineScope,
  private val mockScenarioService: MockScenarioService,
  private val uuidGenerator: UuidGenerator,
  private val inactiveWalletRetryDelay: Duration = 30.seconds,
  private val inactiveWalletMaxRetryDelay: Duration = 10.minutes,
) : TransactionsActivityService, TransactionsActivitySyncWorker {
  private val transactionsCache = MutableStateFlow<List<Transaction>?>(null)
  private val _transactionsState = MutableStateFlow<TransactionsActivityState>(
    TransactionsActivityState.InitialLoading
  )

  override val transactionsState: StateFlow<TransactionsActivityState> = _transactionsState

  private val activeAndInactiveWalletTransactionsCache = MutableStateFlow<List<Transaction>?>(null)
  override val activeAndInactiveWalletTransactions: StateFlow<List<Transaction>?> = activeAndInactiveWalletTransactionsCache

  /**
   * The full account's inactive wallets by f8e keyset id, with the source they loaded from, or null
   * while they load. Loaded again when the account or its keysets change, so a restore, a recovery
   * or a keyset repair later in the same app session picks up its inactive keysets.
   */
  private val inactiveWallets: SharedFlow<InactiveWallets?> =
    accountService.activeAccount()
      .map { it.inactiveWalletSource() }
      .distinctUntilChanged()
      .transformLatest { source ->
        emit(null)
        emit(InactiveWallets(source, if (source == null) emptyMap() else loadInactiveWallets()))
      }
      .flowOn(Dispatchers.IO)
      .shareIn(appScope, SharingStarted.Lazily, replay = 1)

  override suspend fun sync(): Result<Unit, Error> = syncActivity { bitcoinWalletService.sync() }

  override suspend fun syncWithWideLookahead(): Result<Unit, Error> =
    syncActivity { bitcoinWalletService.syncWithWideLookahead() }

  private suspend fun syncActivity(
    syncBitcoin: suspend () -> Result<Unit, Error>,
  ): Result<Unit, Error> =
    coroutineBinding {
      syncBitcoin().bind()
      partnershipTransactionsService.syncPendingTransactions().bind()
    }.logFailure { "Error syncing transactions activity. " }

  override suspend fun executeWork() {
    val expectedTransactionsEnabledFlow = expectedTransactionsPhase2FeatureFlag.flagValue()
    val bitcoinTransactionsFlow = bitcoinWalletService.transactionsData().map {
      it?.transactions.orEmpty()
    }
    val allBitcoinTransactionsFlow = getAllBitcoinTransactionsFlow()
    val partnershipsTransactionsFlow = partnershipTransactionsService.transactions
      .map { transactions -> transactions.filter { it.status != null } }

    combine(
      expectedTransactionsEnabledFlow,
      bitcoinTransactionsFlow,
      allBitcoinTransactionsFlow,
      partnershipsTransactionsFlow,
      mockScenarioService.currentTransactionScenarioFlow()
    ) { expectedTransactionsEnabled, bitcoinTransactions, allBitcoinTransactions, expectedTransactions, transactionScenario ->
      if (transactionScenario != null) {
        val mockTransactions = mockScenarioService.generateTransactions()
        activeAndInactiveWalletTransactionsCache.value = mockTransactions
        return@combine mockTransactions
      }

      val activeTransactions = if (expectedTransactionsEnabled.value) {
        mergeAndSortTransactions(
          partnershipTransactions = expectedTransactions,
          bitcoinTransactions = bitcoinTransactions
        )
      } else {
        bitcoinTransactions.map { BitcoinWalletTransaction(details = it) }
      }

      // Null while the inactive wallets scan, including when they load again for a new account
      // or keyset, so readers of the cache only ever see a complete list.
      activeAndInactiveWalletTransactionsCache.value = allBitcoinTransactions?.let { all ->
        if (expectedTransactionsEnabled.value) {
          mergeAndSortTransactions(
            partnershipTransactions = expectedTransactions,
            bitcoinTransactions = all
          )
        } else {
          all.map { BitcoinWalletTransaction(details = it) }
        }
      }
      activeTransactions
    }.collect { transactionsList ->
      transactionsCache.value = transactionsList

      // Update state based on transactions
      _transactionsState.value = when {
        transactionsList.isEmpty() -> TransactionsActivityState.Empty
        else -> TransactionsActivityState.Loaded(transactionsList)
      }
    }
  }

  override fun transactionById(transactionId: String): Flow<Transaction?> {
    return transactionsCache.map { it?.find { tx -> tx.id == transactionId } }
      .distinctUntilChanged()
  }

  /**
   * Get all Bitcoin transactions from both active and inactive wallets, or null while either is
   * still loading.
   *
   * Both sides are matched to one read of the account. After a keyset switch, the spending wallet
   * is the old keyset's for a while, and the inactive wallets are the old account's until they
   * load again. Combining either with the other side's new data would count a keyset twice or
   * leave one out, and the balance chart keeps the first complete list it gets.
   */
  private fun getAllBitcoinTransactionsFlow(): Flow<List<BitcoinTransaction>?> =
    accountService.activeAccount()
      .flatMapLatest { account ->
        val source = account.inactiveWalletSource()
        combine(
          activeKeysetTransactions(account),
          inactiveWallets.flatMapLatest { inactive ->
            if (inactive == null || inactive.source != source) {
              flowOf(null)
            } else {
              transactionsByKeyset(inactive.wallets).map { it.values.flatten() }
            }
          }
        ) { activeTransactions, inactiveTransactions ->
          if (activeTransactions == null || inactiveTransactions == null) {
            null
          } else {
            (activeTransactions + inactiveTransactions).sortedBy { it.confirmationTime() }
          }
        }
      }

  /**
   * The active keyset's transactions, from its own spending wallet: empty without a full account,
   * and null until that wallet is in place and has loaded them. A loaded wallet with no
   * transactions is an empty list.
   */
  private fun activeKeysetTransactions(account: Account?): Flow<List<BitcoinTransaction>?> {
    val keyset = (account as? FullAccount)?.keybox?.activeSpendingKeyset
      ?: return flowOf(emptyList())
    return bitcoinWalletService.spendingWallet()
      // A keyset's spending wallet is named by its local id.
      .map { wallet -> wallet?.takeIf { it.identifier == keyset.localId } }
      .distinctUntilChanged()
      .flatMapLatest { wallet ->
        wallet?.transactions()
          ?.map<List<BitcoinTransaction>, List<BitcoinTransaction>?> { it }
          ?.onStart { emit(null) }
          ?: flowOf(null)
      }
  }

  override val inactiveKeysetTransactions: Flow<Map<String, List<BitcoinTransaction>>?> =
    inactiveWallets
      .flatMapLatest { inactive ->
        inactive?.let { transactionsByKeyset(it.wallets) } ?: flowOf(null)
      }
      // Emit right away: each inactive wallet is full-scanned first, and the active wallet's
      // activity shouldn't wait for that.
      .onStart { emit(null) }
      .distinctUntilChanged()

  /** Each of [wallets]' confirmed transactions, by f8e keyset id. */
  private fun transactionsByKeyset(
    wallets: Map<String, WatchingWallet>,
  ): Flow<Map<String, List<BitcoinTransaction>>> =
    if (wallets.isEmpty()) {
      flowOf(emptyMap())
    } else {
      // Follow each wallet rather than taking its first value: other readers of the same keyset,
      // like the sweep check, scan it again later and can find late deposits.
      combine(
        wallets.map { (keysetId, wallet) ->
          wallet.transactions().map { transactions ->
            keysetId to transactions.filter {
              it.confirmationStatus is BitcoinTransaction.ConfirmationStatus.Confirmed
            }
          }
        }
      ) { transactionsPerKeyset -> transactionsPerKeyset.toMap() }
    }

  /**
   * Using the current account in [AccountService], load the inactive keysets as [WatchingWallet]
   * instances and full-scan them, keyed by f8e keyset id. Returns an empty map if no account is
   * present.
   *
   * Only returns once every inactive wallet has loaded and scanned, retrying failures with backoff.
   * Balance history is rebuilt from these transactions, so a missing wallet would make it wrong,
   * not just incomplete.
   */
  private suspend fun loadInactiveWallets(): Map<String, WatchingWallet> {
    val descriptors = retryWithBackoff("Failed to fetch inactive keysets") {
      fetchInactiveWalletDescriptors()
    }
    if (descriptors.isEmpty()) return emptyMap()

    // These wallets first load at launch, and the flag reads its default,
    // off, until feature flags load. Wait so a BDK2 session doesn't keep BDK1 wallets.
    featureFlagService.flagsInitialized.first { it }
    val useBdk2 = bdk2FeatureFlag.isEnabled()

    return coroutineScope {
      descriptors.map { (keysetId, descriptor) ->
        async(Dispatchers.IO) {
          val wallet = retryWithBackoff("Failed to load inactive wallet") {
            val walletResult = if (useBdk2) {
              spendingWalletV2Provider.getWallet(descriptor)
            } else {
              watchingWalletProvider.getWallet(descriptor)
            }
            // A full scan, not a sync: the keyset's addresses were handed out by its spending
            // wallet, so a BDK2 sync of this reused watching wallet would miss newer deposits.
            walletResult.andThen { wallet -> wallet.fullScan().map { wallet } }
          }
          keysetId to wallet
        }
      }.awaitAll().toMap()
    }
  }

  /** Each inactive keyset's f8e keyset id and wallet descriptor. */
  private suspend fun fetchInactiveWalletDescriptors():
    Result<List<Pair<String, WatchingWalletDescriptor>>, Throwable> =
    coroutineBinding {
      val account = accountService.getAccount<FullAccount>().getOrElse {
        return@coroutineBinding emptyList<Pair<String, WatchingWalletDescriptor>>()
      }

      val activeKeysetId = account.keybox.activeSpendingKeyset.f8eSpendingKeyset.keysetId

      // Use local keysets if available and authoritative, otherwise fetch from F8e
      val inactiveKeysets = if (account.keybox.canUseKeyboxKeysets) {
        logInfo { "Using local keysets for transaction activity" }
        account.keybox.keysets
      } else {
        logInfo { "Using remote keysets for transaction activity" }
        listKeysetsF8eClient
          .listKeysets(account.config.f8eEnvironment, account.accountId)
          .logNetworkFailure { "Error fetching keysets for comprehensive transaction tracking." }
          .bind()
          .keysets
          .filterIsInstance<LegacyRemoteKeyset>()
          .toSpendingKeysets(uuidGenerator)
      }
        .filter { it.f8eSpendingKeyset.keysetId != activeKeysetId }

      inactiveKeysets.map {
        it.f8eSpendingKeyset.keysetId to it.toWalletDescriptor(account.config.bitcoinNetworkType)
      }
    }

  private suspend fun <T> retryWithBackoff(
    failureMessage: String,
    block: suspend () -> Result<T, Throwable>,
  ): T {
    var retryDelay = inactiveWalletRetryDelay
    while (true) {
      block()
        .onSuccess { return it }
        .logFailure(logLevel = Warn) { "$failureMessage, retrying in $retryDelay" }
      delay(retryDelay)
      retryDelay = (retryDelay * 2).coerceAtMost(inactiveWalletMaxRetryDelay)
    }
  }

  private fun SpendingKeyset.toWalletDescriptor(
    networkType: BitcoinNetworkType,
  ): WatchingWalletDescriptor {
    return WatchingWalletDescriptor(
      identifier = watchingWalletIdentifier,
      networkType = networkType,
      receivingDescriptor = bitcoinMultiSigDescriptorBuilder
        .watchingReceivingDescriptor(
          appPublicKey = appKey.key,
          hardwareKey = hardwareKey.key,
          serverKey = f8eSpendingKeyset.spendingPublicKey.key
        ),
      changeDescriptor = bitcoinMultiSigDescriptorBuilder
        .watchingChangeDescriptor(
          appPublicKey = appKey.key,
          hardwareKey = hardwareKey.key,
          serverKey = f8eSpendingKeyset.spendingPublicKey.key
        )
    )
  }
}

/** What a full account's inactive wallets are loaded from; they load again when it changes. */
private data class InactiveWalletSource(
  val accountId: FullAccountId,
  val activeKeysetId: String,
  val keysetIds: Set<String>,
  val canUseKeyboxKeysets: Boolean,
)

/**
 * Inactive wallets by f8e keyset id, and the [source] they loaded from, which is null without a
 * full account.
 */
private data class InactiveWallets(
  val source: InactiveWalletSource?,
  val wallets: Map<String, WatchingWallet>,
)

private fun Account?.inactiveWalletSource(): InactiveWalletSource? =
  (this as? FullAccount)?.let {
    InactiveWalletSource(
      accountId = it.accountId,
      activeKeysetId = it.keybox.activeSpendingKeyset.f8eSpendingKeyset.keysetId,
      keysetIds = it.keybox.keysets.map { keyset -> keyset.f8eSpendingKeyset.keysetId }.toSet(),
      canUseKeyboxKeysets = it.keybox.canUseKeyboxKeysets
    )
  }
