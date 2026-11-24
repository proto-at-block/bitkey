@file:OptIn(ExperimentalCoroutinesApi::class)

package build.wallet.bitcoin.transactions

import build.wallet.LoadableValue.LoadedValue
import build.wallet.account.AccountService
import build.wallet.account.AccountStatus
import build.wallet.account.AccountStatus.*
import build.wallet.asLoadableValue
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.blockchain.BitcoinBlockchain
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimator
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRatesByPriority
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.bitcoin.transactions.BitcoinWalletServiceImpl.Balances.LoadedBalance
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.ImmatureCoinbaseUtxosError
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitcoin.wallet.SpendingWalletV2Impl
import build.wallet.bitcoin.wallet.WalletInitialSyncStatus
import build.wallet.bitcoin.wallet.WalletInitialSyncStatus.NotRequired
import build.wallet.bitkey.account.Account
import build.wallet.bitkey.account.FullAccount
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.ensureNotNull
import build.wallet.keybox.wallet.AppSpendingWalletProvider
import build.wallet.logging.LogLevel.Warn
import build.wallet.logging.logFailure
import build.wallet.money.FiatMoney
import build.wallet.money.currency.FiatCurrency
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.money.exchange.CurrencyConverter
import build.wallet.money.exchange.ExchangeRateService
import build.wallet.platform.app.AppSessionManager
import build.wallet.platform.app.AppSessionState
import com.github.michaelbull.result.*
import com.github.michaelbull.result.coroutines.coroutineBinding
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@BitkeyInject(AppScope::class)
class BitcoinWalletServiceImpl(
  private val currencyConverter: CurrencyConverter,
  private val accountService: AccountService,
  private val appSpendingWalletProvider: AppSpendingWalletProvider,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val appSessionManager: AppSessionManager,
  private val outgoingTransactionDetailDao: OutgoingTransactionDetailDao,
  private val bitcoinBlockchain: BitcoinBlockchain,
  private val exchangeRateService: ExchangeRateService,
  private val feeRateEstimator: BitcoinFeeRateEstimator,
  private val bitcoinWalletSyncFrequency: BitcoinWalletSyncFrequency,
) : BitcoinWalletService, BitcoinWalletSyncWorker {
  private val spendingWallet = MutableStateFlow<SpendingWallet?>(null)
  private val transactionsData = MutableStateFlow<TransactionsData?>(null)
  private val initialSyncStatus = MutableStateFlow<WalletInitialSyncStatus>(NotRequired)
  private val exchangeRates =
    exchangeRateService.exchangeRates
      .mapLatest { exchangeRates ->
        val fiatCurrency = fiatCurrencyPreferenceRepository.fiatCurrencyPreference.value
        exchangeRates.filter {
          it.toCurrency == fiatCurrency.textCode || it.fromCurrency == fiatCurrency.textCode
        }
      }
      .distinctUntilChanged()

  private var periodicSyncJob: Job? = null

  override suspend fun executeWork() {
    coroutineScope {
      launch {
        accountService.accountStatus()
          .mapLatest { it.get().toSpendingKeyset() }
          .distinctUntilChanged() // If the keyset hasn't changed, neither has the wallet.
          .flatMapLatest { keys ->
            val wallet = keys?.let { appSpendingWalletProvider.getSpendingWallet(keys).get() }
            spendingWallet.emit(wallet)

            // Cancel any existing periodic sync
            periodicSyncJob?.cancel()

            // Make sure to initialize the balance and transactions before the sync occurs so that
            // the call to sync doesn't block fetching the balance and transactions
            wallet?.initializeBalanceAndTransactions()

            // Also, launch a period sync for the spending wallet (whenever one is available).
            periodicSyncJob = wallet?.launchPeriodicSync(
              scope = this,
              interval = bitcoinWalletSyncFrequency.value
            )

            wallet.toTransactionsData()
          }.collect(transactionsData)
      }

      launch {
        // Manually sync whenever the app is foregrounded (which includes launch) to ensure we're as
        // up to date as possible. This also checks a wider window of unrevealed addresses than the
        // periodic sync does.
        combine(
          spendingWallet,
          appSessionManager.appSessionState
        ) { wallet, appSessionState ->
          if (wallet != null && appSessionState == AppSessionState.FOREGROUND) {
            wallet.syncWithWideLookahead()
          }
        }.collectLatest {}
      }

      launch {
        spendingWallet
          .flatMapLatest { wallet ->
            wallet?.initialSyncStatus() ?: flowOf(NotRequired)
          }
          .collectLatest { status ->
            initialSyncStatus.value = status
          }
      }
    }
  }

  override fun spendingWallet() = spendingWallet

  override fun transactionsData() = transactionsData

  override fun initialSyncStatus() = initialSyncStatus

  override suspend fun sync(): Result<Unit, Error> {
    return spendingWallet.value?.sync() ?: Ok(Unit)
  }

  override suspend fun syncWithWideLookahead(): Result<Unit, Error> {
    return spendingWallet.value?.syncWithWideLookahead() ?: Ok(Unit)
  }

  private fun SpendingWallet?.toTransactionsData(): Flow<TransactionsData?> {
    if (this == null) return flowOf(null)

    return combine(
      balances(this),
      transactions().asLoadableValue(),
      unspentOutputs().asLoadableValue()
    ) { balance, transactions, unspentOutputs ->
      if (balance is LoadedBalance && transactions is LoadedValue && unspentOutputs is LoadedValue) {
        val utxos = groupUtxos(
          allUtxos = unspentOutputs.value,
          transactions = transactions.value
        )

        utxos.fold(
          success = {
            TransactionsData(
              balance = balance.bitcoinBalance,
              transactions = transactions.value.toImmutableList(),
              utxos = it,
              fiatBalance = balance.fiatBalance
            )
          },
          failure = { null }
        )
      } else {
        null
      }
    }
  }

  /**
   * Returns wallet's UTXOs, grouped by confirmation status.
   */
  private suspend fun groupUtxos(
    allUtxos: List<BdkUtxo>,
    transactions: List<BitcoinTransaction>,
  ): Result<Utxos, Error> =
    coroutineBinding<Utxos, Error> {
      // Use Default dispatcher for filtering and grouping UTXOs.
      withContext(Dispatchers.Default) {
        // IDs of wallet's confirmed transactions.
        val confirmedTransactionIds = transactions
          .filter { it.confirmationStatus is Confirmed }
          .map { tx -> tx.id }
          .toSet()

        // Group UTXOs by confirmation status.
        val (confirmedUtxos, unconfirmedUtxos) = allUtxos
          .partition { utxo -> utxo.outPoint.txid in confirmedTransactionIds }

        Utxos(
          confirmed = confirmedUtxos.toSet(),
          unconfirmed = unconfirmedUtxos.toSet()
        )
      }
    }.logFailure { "Error loading wallet UTXOs." }

  private fun AccountStatus?.toSpendingKeyset() =
    when (this) {
      is ActiveAccount -> getSpendingKeysetForAccount(account)
      is OnboardingAccount, is LiteAccountUpgradingToFullAccount, NoAccount, null -> null
    }

  private fun getSpendingKeysetForAccount(account: Account) =
    when (account) {
      is FullAccount -> account.keybox.activeSpendingKeyset
      else -> null
    }

  private fun balances(spendingWallet: SpendingWallet) =
    combine(
      spendingWallet.balance().asLoadableValue(),
      // Recalculate if currency changes
      fiatCurrencyPreferenceRepository.fiatCurrencyPreference,
      // Recalculate if the exchange rate for the fiatCurrency changes
      exchangeRates
    ) { bitcoinBalance, fiatCurrency, _ ->
      if (bitcoinBalance is LoadedValue) {
        LoadedBalance(
          bitcoinBalance = bitcoinBalance.value,
          fiatBalance = bitcoinBalance.fiatBalance(fiatCurrency)
        )
      } else {
        Balances.LoadingBalance
      }
    }
      .distinctUntilChanged()

  private suspend fun LoadedValue<BitcoinBalance>.fiatBalance(fiatCurrency: FiatCurrency) =
    currencyConverter
      .convert(
        fromAmount = this.value.total,
        toCurrency = fiatCurrency,
        atTime = null
      ).firstOrNull() as? FiatMoney

  override suspend fun broadcast(
    psbt: Psbt,
    estimatedTransactionPriority: EstimatedTransactionPriority,
  ): Result<BroadcastDetail, Error> {
    val wallet = spendingWallet.value
    val isBdk2 = wallet is SpendingWalletV2Impl

    return coroutineBinding {
      // BDK2 builds don't reserve their change, so reserve it before publishing, in case the
      // transaction is published but the response is lost. Then record the published transaction
      // in the wallet rather than rely on the sync below, which can fail. Publishing and recording
      // run to completion even if the caller is cancelled, such as the send screen closing, so a
      // published transaction is always recorded.
      val broadcastDetail = withContext(NonCancellable) {
        wallet?.reserveChange(psbt = psbt)
          ?.logFailure(logLevel = Warn) { "Failed to reserve change before broadcast" }
        bitcoinBlockchain.broadcast(psbt = psbt).onSuccess { detail ->
          wallet?.recordBroadcastTransaction(psbt = psbt, broadcastTime = detail.broadcastTime)
            ?.logFailure(logLevel = Warn) { "Failed to record broadcast transaction" }
        }
      }.bind()

      // When we successfully broadcast the transaction, store the transaction details and
      // exchange rate.
      val exchangeRates = exchangeRateService.exchangeRates.value
      val estimatedConfirmationTime =
        broadcastDetail.broadcastTime + estimatedTransactionPriority.toDuration()
      outgoingTransactionDetailDao
        .insert(
          broadcastTime = broadcastDetail.broadcastTime,
          transactionId = broadcastDetail.transactionId,
          estimatedConfirmationTime = estimatedConfirmationTime,
          exchangeRates = exchangeRates
        )
        .logFailure { "Error persisting outgoing transaction and its exchange rates." }
        .bind()

      sync().bind()

      broadcastDetail
    }.logFailure {
      if (isBdk2) {
        "BDK2 broadcast failed"
      } else {
        "Error broadcasting transaction"
      }
    }
  }

  override suspend fun createPsbtsForSendAmount(
    sendAmount: BitcoinTransactionSendAmount,
    recipientAddress: BitcoinAddress,
    selectedOutPoints: Set<BdkOutPoint>,
  ): Result<PsbtsForSendAmount, Error> =
    coroutineBinding {
      val wallet = spendingWallet.value
      ensureNotNull(wallet) { Error("No spending wallet found.") }

      val balance = when (val data = transactionsData.value) {
        null -> null
        else -> data.balance
      }
      ensureNotNull(balance) { Error("No balance available") }

      val feeRates = feeRateEstimator.getEstimatedFeeRates(wallet.networkType)
        .bind()

      when (sendAmount) {
        is BitcoinTransactionSendAmount.ExactAmount -> createExactAmountPsbts(
          wallet = wallet,
          recipientAddress = recipientAddress,
          sendAmount = sendAmount,
          feeRates = feeRates,
          selectedOutPoints = selectedOutPoints
        ).bind()
        is BitcoinTransactionSendAmount.SendAll -> createSendAllPsbts(
          wallet = wallet,
          recipientAddress = recipientAddress,
          feeRates = feeRates,
          selectedOutPoints = selectedOutPoints
        ).bind()
      }
    }

  private suspend fun createSendAllPsbts(
    wallet: SpendingWallet,
    recipientAddress: BitcoinAddress,
    feeRates: FeeRatesByPriority,
    selectedOutPoints: Set<BdkOutPoint>,
  ) = coroutineBinding {
    val sixtyMinutesPsbt = wallet.createSignedPsbt(
      constructionType = SpendingWallet.PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(feeRate = feeRates.hourFeeRate),
        coinSelectionStrategy = manualSelectionOr(selectedOutPoints) { CoinSelectionStrategy.Default }
      )
    ).mapError { error -> psbtCreationError("60 minutes", error, selectedOutPoints) }
      .bind()

    val thirtyMinutesPsbt = wallet.createSignedPsbt(
      constructionType = SpendingWallet.PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(feeRate = feeRates.halfHourFeeRate),
        coinSelectionStrategy = manualSelectionOr(selectedOutPoints) { CoinSelectionStrategy.Default }
      )
    ).getOrElse {
      // Faster rates can leave too little to fund the drain output. Keep the slower option.
      return@coroutineBinding PsbtsForSendAmount(
        fastest = null,
        thirtyMinutes = null,
        sixtyMinutes = sixtyMinutesPsbt
      )
    }

    val fastestPsbt = wallet.createSignedPsbt(
      constructionType = SpendingWallet.PsbtConstructionMethod.Regular(
        recipientAddress = recipientAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(feeRate = feeRates.fastestFeeRate),
        coinSelectionStrategy = manualSelectionOr(selectedOutPoints) { CoinSelectionStrategy.Default }
      )
    ).getOrElse {
      return@coroutineBinding PsbtsForSendAmount(
        fastest = null,
        thirtyMinutes = thirtyMinutesPsbt,
        sixtyMinutes = sixtyMinutesPsbt
      )
    }

    PsbtsForSendAmount(
      fastest = fastestPsbt,
      thirtyMinutes = thirtyMinutesPsbt,
      sixtyMinutes = sixtyMinutesPsbt
    )
  }

  private suspend fun createExactAmountPsbts(
    wallet: SpendingWallet,
    recipientAddress: BitcoinAddress,
    sendAmount: BitcoinTransactionSendAmount.ExactAmount,
    feeRates: FeeRatesByPriority,
    selectedOutPoints: Set<BdkOutPoint>,
  ): Result<PsbtsForSendAmount, Error> =
    coroutineBinding {
      // Build the slowest psbt we support
      val sixtyMinutesPsbt = wallet.createSignedPsbt(
        constructionType = SpendingWallet.PsbtConstructionMethod.Regular(
          recipientAddress = recipientAddress,
          amount = sendAmount,
          feePolicy = FeePolicy.Rate(feeRate = feeRates.hourFeeRate),
          coinSelectionStrategy = manualSelectionOr(selectedOutPoints) { CoinSelectionStrategy.Default }
        )
      ).mapError { error -> psbtCreationError("60 minutes", error, selectedOutPoints) }
        .bind()

      // BDK's default coin selection isn't deterministic so we need to use the inputs from the
      // previous PSBTs to ensure that the same inputs are used for the next PSBTs.

      // Build the next fastest psbt using the outpoints of the previous psbt
      val thirtyMinutesPsbt = wallet.createSignedPsbt(
        constructionType = SpendingWallet.PsbtConstructionMethod.Regular(
          recipientAddress = recipientAddress,
          amount = sendAmount,
          feePolicy = FeePolicy.Rate(feeRate = feeRates.halfHourFeeRate),
          coinSelectionStrategy = manualSelectionOr(selectedOutPoints) {
            CoinSelectionStrategy.Preselected(sixtyMinutesPsbt.inputs)
          }
        )
      ).getOrElse {
        return@coroutineBinding PsbtsForSendAmount(
          fastest = null,
          thirtyMinutes = null,
          sixtyMinutes = sixtyMinutesPsbt
        )
      }

      // Build the fastest psbt using the outpoints of the previous psbt
      val fastestPsbt = wallet.createSignedPsbt(
        constructionType = SpendingWallet.PsbtConstructionMethod.Regular(
          recipientAddress = recipientAddress,
          amount = sendAmount,
          feePolicy = FeePolicy.Rate(feeRate = feeRates.fastestFeeRate),
          coinSelectionStrategy = manualSelectionOr(selectedOutPoints) {
            CoinSelectionStrategy.Preselected(thirtyMinutesPsbt.inputs)
          }
        )
      ).getOrElse {
        return@coroutineBinding PsbtsForSendAmount(
          fastest = null,
          thirtyMinutes = thirtyMinutesPsbt,
          sixtyMinutes = sixtyMinutesPsbt
        )
      }

      PsbtsForSendAmount(
        fastest = fastestPsbt,
        thirtyMinutes = thirtyMinutesPsbt,
        sixtyMinutes = sixtyMinutesPsbt
      )
    }

  /**
   * Uses the customer's manual UTXO selection when present. Otherwise falls back to [automatic].
   *
   * Manual selection is applied to every priority so all three PSBTs spend the same inputs.
   */
  private inline fun manualSelectionOr(
    selectedOutPoints: Set<BdkOutPoint>,
    automatic: () -> CoinSelectionStrategy,
  ): CoinSelectionStrategy =
    if (selectedOutPoints.isEmpty()) {
      automatic()
    } else {
      CoinSelectionStrategy.ManuallySelected(selectedOutPoints)
    }

  /**
   * Builds the error returned when a PSBT can't be created.
   *
   * The BDK cause is deliberately not attached. BDK error messages and their nested causes can
   * include wallet amounts, such as the needed and available values on insufficient funds, and
   * callers log this error to telemetry. Only the cause's type is kept.
   *
   * [ImmatureCoinbaseUtxosError] is returned as is, because its message has no wallet data.
   */
  private fun psbtCreationError(
    priority: String,
    cause: Throwable,
    selectedOutPoints: Set<BdkOutPoint>,
  ): Error {
    if (cause is ImmatureCoinbaseUtxosError) return cause

    return when {
      cause is BdkError.InsufficientFunds && selectedOutPoints.isNotEmpty() ->
        InsufficientFundsForSendError(
          "Error creating PSBT for $priority. Selected UTXOs do not contain enough spendable value."
        )
      cause is BdkError.InsufficientFunds ->
        InsufficientFundsForSendError(
          "Error creating PSBT for $priority. Wallet does not contain enough spendable value."
        )
      else -> Error("Error creating PSBT for $priority (${cause::class.simpleName})")
    }
  }

  /**
   * A simple private wrapper around bitcoin and fiat balances.
   */
  private sealed interface Balances {
    data object LoadingBalance : Balances

    data class LoadedBalance(
      val bitcoinBalance: BitcoinBalance,
      val fiatBalance: FiatMoney?,
    ) : Balances
  }
}
