package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.*
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.bdk.*
import build.wallet.bitcoin.blockchain.BitcoinBlockchain
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimator
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.*
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod.*
import build.wallet.catchingResult
import build.wallet.coroutines.flow.launchTicker
import build.wallet.ensure
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.toByteString
import build.wallet.logging.logFailure
import build.wallet.money.BitcoinMoney
import build.wallet.platform.app.AppSessionManager
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.flatMap
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import com.github.michaelbull.result.onSuccess
import com.github.michaelbull.result.recoverIf
import com.ionspin.kotlin.bignum.integer.toBigInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.datetime.Instant
import kotlin.collections.fold
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

class SpendingWalletImpl(
  override val identifier: String,
  private val bdkWallet: BdkWallet,
  override val networkType: BitcoinNetworkType,
  private val bdkTransactionMapper: BdkTransactionMapper,
  private val bdkWalletSyncer: BdkWalletSyncer,
  private val bdkPsbtBuilder: BdkPartiallySignedTransactionBuilder,
  private val bdkTxBuilderFactory: BdkTxBuilderFactory,
  private val bdkAddressBuilder: BdkAddressBuilder,
  private val bdkBumpFeeTxBuilderFactory: BdkBumpFeeTxBuilderFactory,
  private val appSessionManager: AppSessionManager,
  private val bitcoinFeeRateEstimator: BitcoinFeeRateEstimator,
  private val bitcoinBlockchain: BitcoinBlockchain,
  private val syncContext: CoroutineContext = Dispatchers.IO,
  private val feeBumpAllowShrinkingChecker: FeeBumpAllowShrinkingChecker,
  private val walletDescriptor: WalletDescriptor,
  private val feeBumpVerifier: FeeBumpVerifier,
  private val speedUpVerificationFeatureFlag: SpeedUpVerificationFeatureFlag,
) : SpendingWallet {
  private val balanceState = MutableStateFlow<BitcoinBalance?>(null)
  private val transactionsState =
    MutableStateFlow<List<BitcoinTransaction>?>(null)
  private val unspentOutputsState = MutableStateFlow<List<BdkUtxo>?>(null)

  // The wallet's history from the last transactions read, collected so that reading UTXOs doesn't
  // list the wallet's transactions a second time. Reads aren't serialized with syncs, so this can
  // be older than the UTXOs. Whether a transaction is a coinbase never changes, so an older history
  // is only missing transactions, and a UTXO read refreshes it when it's missing a UTXO's
  // transaction.
  private val historyState = MutableStateFlow<TransactionHistory?>(null)

  override suspend fun initializeBalanceAndTransactions() {
    getBalance().onSuccess { balanceState.value = it }
    getTransactions().onSuccess { transactionsState.value = it }
    getUnspentOutputs().onSuccess { unspentOutputsState.value = it }
  }

  override suspend fun sync(): Result<Unit, Error> = sync(waitForInFlightSync = false)

  override suspend fun fullScan(): Result<Unit, Error> = sync(waitForInFlightSync = true)

  private suspend fun sync(waitForInFlightSync: Boolean): Result<Unit, Error> =
    coroutineBinding {
      bdkWalletSyncer.sync(bdkWallet, networkType, waitForInFlightSync)
        .logFailure { "Error syncing wallet" }
        .bind()

      getTransactions()
        .logFailure { "Error getting transactions" }
        .bind()
        .also { transactionsState.value = it }

      getBalance()
        .logFailure { "Error getting balance" }
        .bind()
        .also { balanceState.value = it }

      getUnspentOutputs()
        .logFailure { "Error retrieving UTXOs" }
        .bind()
        .also { unspentOutputsState.value = it }
    }

  override fun launchPeriodicSync(
    scope: CoroutineScope,
    interval: Duration,
  ): Job {
    return scope.launchTicker(interval, syncContext) {
      if (appSessionManager.isAppForegrounded()) {
        sync()
      }
    }
  }

  override suspend fun getNewAddress(): Result<BitcoinAddress, Error> {
    return getAddress(BdkAddressIndex.New)
  }

  override suspend fun getNewAddressInfo(): Result<BitcoinAddressInfo, Error> {
    return bdkWallet
      .getAddress(BdkAddressIndex.New).result
      .map { bdkAddressInfo ->
        BitcoinAddressInfo(
          address = BitcoinAddress(bdkAddressInfo.address.asString()),
          index = bdkAddressInfo.index.toUInt()
        )
      }
      .logFailure { "Error getting new address with index for wallet." }
  }

  override suspend fun peekAddress(index: UInt): Result<BitcoinAddress, Error> {
    return getAddress(BdkAddressIndex.Peek(index))
  }

  override suspend fun revealAddress(index: UInt): Result<BitcoinAddress, Error> {
    return peekAddress(index)
  }

  override suspend fun getLastUnusedAddress(): Result<BitcoinAddress, Error> {
    return getAddress(BdkAddressIndex.LastUnused)
  }

  private suspend fun getAddress(index: BdkAddressIndex): Result<BitcoinAddress, Error> {
    return bdkWallet
      .getAddress(index).result
      .map { BitcoinAddress(it.address.asString()) }
      .logFailure { "Error getting new address for wallet." }
  }

  override suspend fun isMine(address: BitcoinAddress): Result<Boolean, Error> {
    return bdkAddressBuilder.build(address.address, networkType.bdkNetwork)
      .result
      .flatMap { bdkAddress ->
        isMine(bdkAddress.scriptPubkey())
      }
  }

  override suspend fun isMine(scriptPubKey: BdkScript): Result<Boolean, Error> {
    return bdkWallet.isMine(scriptPubKey).result
  }

  override fun balance(): Flow<BitcoinBalance> = balanceState.filterNotNull()

  override fun transactions(): Flow<List<BitcoinTransaction>> = transactionsState.filterNotNull()

  override fun unspentOutputs(): Flow<List<BdkUtxo>> = unspentOutputsState.filterNotNull()

  private suspend fun getBalance(): Result<BitcoinBalance, Error> {
    return bdkWallet
      .getBalance().result
      .map { it.toBitcoinBalance() }
      .logFailure { "Error getting balance for wallet." }
  }

  override suspend fun signPsbt(psbt: Psbt): Result<Psbt, Throwable> =
    coroutineBinding {
      val bdkPsbt =
        withContext(Dispatchers.BdkIO) {
          bdkPsbtBuilder.build(psbt.base64).result.bind().also {
            bdkWallet.sign(it).result.bind()
          }
        }

      catchingResult { psbt.copy(base64 = bdkPsbt.serialize()) }.bind()
    }.logFailure { "Error signing a psbt." }

  private suspend fun getTransactions(): Result<List<BitcoinTransaction>, BdkError> =
    coroutineBinding {
      val bdkTransactions = bdkWallet.listTransactions(includeRaw = true).result.bind()
      historyState.value = bdkTransactions.toTransactionHistory()

      bdkTransactions
        .map {
          bdkTransactionMapper.createTransaction(
            bdkTransaction = it,
            bdkNetwork = networkType.bdkNetwork,
            bdkWallet = bdkWallet
          )
        }
        // Desc sorting by timestamp, either confirmation time or broadcast time,
        // making sure that pending transactions without a stored broadcast time
        // still go first
        .sortedByDescending { txn ->
          when (val status = txn.confirmationStatus) {
            is BitcoinTransaction.ConfirmationStatus.Confirmed -> status.blockTime.timestamp
            is BitcoinTransaction.ConfirmationStatus.Pending ->
              txn.broadcastTime
                ?: Instant.DISTANT_FUTURE
          }
        }
    }.logFailure { "Error getting bitcoin transactions for wallet." }

  private fun BdkBalance.toBitcoinBalance() =
    BitcoinBalance(
      immature = BitcoinMoney.sats(immature),
      trustedPending = BitcoinMoney.sats(trustedPending),
      untrustedPending = BitcoinMoney.sats(untrustedPending),
      confirmed = BitcoinMoney.sats(confirmed),
      spendable = BitcoinMoney.sats(spendable),
      total = BitcoinMoney.sats(total)
    )

  override suspend fun createSignedPsbt(
    constructionType: PsbtConstructionMethod,
  ): Result<Psbt, Throwable> =
    coroutineBinding {
      val unsignedPsbt = when (constructionType) {
        is Regular -> createPsbt(
          recipientAddress = constructionType.recipientAddress,
          amount = constructionType.amount,
          feePolicy = constructionType.feePolicy,
          coinSelectionStrategy = constructionType.coinSelectionStrategy
        ).bind()

        is DrainAllFromUtxos -> createPsbtFromUtxos(
          recipientAddress = constructionType.recipientAddress,
          utxos = constructionType.utxos,
          feePolicy = constructionType.feePolicy
        ).bind()

        is FeeBump -> createFeeBumpedPsbt(
          txid = constructionType.txid,
          feeRate = constructionType.feeRate
        ).bind()

        is FeeBumpWithDrain -> {
          // FeeBumpWithDrain is only supported in SpendingWalletV2Impl (BDK2)
          // Legacy BDK handles output shrinking via allow_shrinking in createFeeBumpedPsbt
          Err(Error("FeeBumpWithDrain is not supported in legacy SpendingWalletImpl")).bind()
        }

        is Cpfp -> createCpfpPsbt(constructionType).bind()
      }

      signPsbt(unsignedPsbt).bind()
    }

  override suspend fun isBalanceSpendable(): Result<Boolean, Error> =
    coroutineBinding {
      val destinationAddress = getLastUnusedAddress().bind()

      val feeRate =
        bitcoinFeeRateEstimator.estimatedFeeRateForTransaction(
          networkType = networkType,
          estimatedTransactionPriority = EstimatedTransactionPriority.THIRTY_MINUTES
        )

      createPsbt(
        recipientAddress = destinationAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(feeRate)
      )
        .mapError { it as Error }
        .recoverIf(
          predicate = { it is BdkError.InsufficientFunds },
          transform = { false }
        )
        .map { true }
        .bind()
    }

  /**
   * Creates a PSBT using BDK. If [bdkWallet] was created with signing descriptor, the resulting
   * psbt will be signed appropriately. Otherwise, an unsigned psbt will be created.
   */
  override suspend fun createPsbt(
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    feePolicy: FeePolicy,
    coinSelectionStrategy: CoinSelectionStrategy,
  ): Result<Psbt, Throwable> =
    coroutineBinding {
      ensureSelectionIsMature(coinSelectionStrategy).bind()

      withContext(Dispatchers.BdkIO) {
        val bdkAddress = bdkAddressBuilder.build(recipientAddress.address, networkType.bdkNetwork)
          .result
          .logFailure { "Error creating BdkAddress" }
          .bind()

        val txBuilderResult =
          bdkTxBuilderFactory.txBuilder()
            .destination(bdkAddress, amount)
            .feePolicy(feePolicy)
            .coinSelectionStrategy(coinSelectionStrategy)
            .enableRbf()
            .finish(bdkWallet)
            .result
            .bind()

        txBuilderResult
          .getPsbt(bdkWallet)
          .bind()
      }
    }

  /**
   * Reads UTXOs, using the history collected by [getTransactions]. When that isn't available or
   * doesn't include every UTXO's transaction, the history is read again after the UTXOs.
   *
   * Legacy BDK doesn't report coinbase status or confirmation height for UTXOs, so they're taken
   * from the transactions that created them.
   */
  private suspend fun getUnspentOutputs(): Result<List<BdkUtxo>, Error> =
    coroutineBinding {
      val utxos = bdkWallet.listUnspent().result.bind()
      val history = historyState.value
        ?.takeIf { cached -> utxos.all { it.outPoint.txid in cached.txids } }
        ?: bdkWallet.listTransactions(includeRaw = true).result.bind()
          .toTransactionHistory()
          .also { historyState.value = it }

      val coinbaseHeights = history.coinbaseHeights
      utxos.map { utxo ->
        if (utxo.outPoint.txid in coinbaseHeights) {
          utxo.copy(isCoinbase = true, confirmationHeight = coinbaseHeights[utxo.outPoint.txid])
        } else {
          utxo
        }
      }
    }

  private suspend fun ensureSelectionIsMature(
    coinSelectionStrategy: CoinSelectionStrategy,
  ): Result<Unit, Throwable> {
    if (coinSelectionStrategy !is CoinSelectionStrategy.ManuallySelected) return Ok(Unit)
    return ensureSelectionIsMature(coinSelectionStrategy.outPoints)
  }

  /**
   * Fails when [selectedOutPoints] include immature coinbase outputs. BDK skips its coinbase
   * maturity check for inputs added with `addUtxos`, so without this the transaction would build
   * and sign, then be rejected at broadcast.
   */
  private suspend fun ensureSelectionIsMature(
    selectedOutPoints: Set<BdkOutPoint>,
  ): Result<Unit, Throwable> =
    coroutineBinding {
      // Uses the UTXOs from the last read, only reading them again when they don't cover the
      // selection, so building a PSBT doesn't list the wallet's transactions.
      val unspentOutputs = unspentOutputsState.value
        ?.takeIf { cached -> cached.mapTo(HashSet()) { it.outPoint }.containsAll(selectedOutPoints) }
        ?: getUnspentOutputs().bind()
      val selectedCoinbaseUtxos = unspentOutputs
        .filter { it.isCoinbase && it.outPoint in selectedOutPoints }
      // The tip is only needed, and only fetched, when the selection has coinbase outputs.
      if (selectedCoinbaseUtxos.isEmpty()) return@coroutineBinding

      val chainTipHeight = bitcoinBlockchain.getLatestBlockHeight().bind()
      val immatureOutPoints = selectedCoinbaseUtxos
        .filter { it.isImmatureCoinbase(chainTipHeight) }
        .map { it.outPoint }
        .toSet()
      ensure(immatureOutPoints.isEmpty()) { ImmatureCoinbaseUtxosError(immatureOutPoints) }
    }

  /**
   * Creates a fee-bumped PSBT with BDK
   */
  private suspend fun createFeeBumpedPsbt(
    txid: String,
    feeRate: FeeRate,
  ): Result<Psbt, Throwable> =
    coroutineBinding {
      withContext(Dispatchers.BdkIO) {
        var bumpFeeTxBuilder =
          bdkBumpFeeTxBuilderFactory.bumpFeeTxBuilder(txid, feeRate.satsPerVByte)
            .enableRbf()

        val shrinkingScript = feeBumpAllowShrinkingChecker.allowShrinkingOutputScript(
          txid = txid,
          bdkWallet = bdkWallet
        ).bind()
        if (shrinkingScript != null) {
          bumpFeeTxBuilder = bumpFeeTxBuilder.allowShrinking(shrinkingScript)
        }

        val psbtResult =
          bumpFeeTxBuilder
            .finish(bdkWallet)
            .result
            .bind()

        verifyFeeBump(txid, psbtResult).bind()

        psbtResult
          .toPsbt(bdkWallet)
          .bind()
      }
    }

  /**
   * Checks a fee bump BDK built before the wallet signs it, so that Speed Up only signs a
   * replacement for an original this wallet signed. Skipped unless
   * [SpeedUpVerificationFeatureFlag] is enabled. See [FeeBumpVerifier].
   */
  private suspend fun verifyFeeBump(
    originalTxid: String,
    replacement: BdkPartiallySignedTransaction,
  ): Result<Unit, Throwable> =
    coroutineBinding {
      if (!speedUpVerificationFeatureFlag.isEnabled()) return@coroutineBinding

      val transactions = bdkWallet.listTransactions(includeRaw = true).result.bind()
        .mapNotNull { details -> details.transaction?.let { details.txid to it } }
        .toMap()
      val original = transactions[originalTxid]
        ?: Err(FeeBumpVerificationError(FeeBumpRejection.EvidenceUnavailable)).bind()
      val parents = original.input()
        .map { it.outpoint.txid }
        .distinct()
        .mapNotNull { transactions[it] }

      val request = FeeBumpVerificationRequest(
        originalTxid = originalTxid,
        originalTx = original.serialize().toByteString(),
        parentTxs = parents.map { it.serialize().toByteString() },
        walletDescriptor = walletDescriptor,
        replacementPsbt = replacement.serialize()
      )
      when (val verification = feeBumpVerifier.verify(request)) {
        FeeBumpVerification.Approved -> Unit
        is FeeBumpVerification.Rejected ->
          Err(FeeBumpVerificationError(verification.reason)).bind()
      }
    }

  /**
   * Creates a CPFP PSBT that spends a single UTXO and drains to a recipient address.
   */
  private suspend fun createCpfpPsbt(
    constructionType: PsbtConstructionMethod.Cpfp,
  ): Result<Psbt, Throwable> =
    coroutineBinding {
      withContext(Dispatchers.BdkIO) {
        val bdkAddress = bdkAddressBuilder.build(
          constructionType.recipientAddress.address,
          networkType.bdkNetwork
        )
          .result
          .logFailure { "Error creating BdkAddress for CPFP" }
          .bind()

        val txBuilderResult = bdkTxBuilderFactory.txBuilder()
          .addUtxos(listOf(constructionType.utxoOutpoint))
          .manuallySelectedOnly()
          .drainTo(address = bdkAddress)
          .feePolicy(constructionType.feePolicy)
          .enableRbf()
          .finish(bdkWallet)
          .result
          .bind()

        txBuilderResult
          .getPsbt(bdkWallet)
          .bind()
      }
    }.logFailure { "Error creating a CPFP PSBT." }

  private suspend fun createPsbtFromUtxos(
    recipientAddress: BitcoinAddress,
    utxos: Set<BdkUtxo>,
    feePolicy: FeePolicy,
  ): Result<Psbt, Throwable> =
    coroutineBinding {
      ensure(utxos.isNotEmpty()) { Error("UTXOs can't be empty.") }
      ensureSelectionIsMature(utxos.map { it.outPoint }.toSet()).bind()

      withContext(Dispatchers.BdkIO) {
        val bdkAddress = bdkAddressBuilder.build(recipientAddress.address, networkType.bdkNetwork)
          .result
          .logFailure { "Error creating BdkAddress" }
          .bind()

        // Uses addUtxos + drainTo as per BDK docs recommendation:
        // https://docs.rs/bdk/latest/bdk/wallet/tx_builder/struct.TxBuilder.html#method.drain_to.
        val txBuilderResult = bdkTxBuilderFactory.txBuilder()
          // Add UTXOs
          .addUtxos(utxos.map { it.outPoint })
          // Add address
          .drainTo(address = bdkAddress)
          // Add fee rate
          .feePolicy(feePolicy)
          .enableRbf()
          .finish(bdkWallet)
          .result
          .bind()

        txBuilderResult
          .getPsbt(bdkWallet)
          .bind()
      }
    }.logFailure { "Error creating a PSBT from UTXOs." }
}

private suspend fun BdkTxBuilderResult.getPsbt(myWallet: BdkWallet): Result<Psbt, BdkError> =
  coroutineBinding { psbt.toPsbt(myWallet = myWallet).bind() }

private suspend fun BdkPartiallySignedTransaction.toPsbt(
  myWallet: BdkWallet,
): Result<Psbt, BdkError> =
  coroutineBinding {
    when (val feeSats = feeAmount()?.toBigInteger()) {
      null -> {
        val message = "Psbt is missing network fee amount. psbt=${serialize()}"
        Err(BdkError.Psbt(message = message, cause = IllegalStateException(message)))
      }

      else -> {
        val amountSats = extractTx().output()
          .filter { !myWallet.isMine(it.scriptPubkey).result.bind() }
          .fold(0UL) { acc, output ->
            acc + output.value
          }

        Ok(
          Psbt(
            id = txid(),
            base64 = serialize(),
            fee = Fee(amount = BitcoinMoney.sats(feeSats)),
            vsize = extractTx().vsize().toLong(),
            numOfInputs = extractTx().input().size,
            amountSats = amountSats,
            inputs = extractTx().input().toSet(),
            outputs = extractTx().output().toSet()
          )
        )
      }
    }.bind()
  }

/**
 * Txids in the wallet's history as of one read, and the confirmation heights (null when
 * unconfirmed) of the coinbase transactions among them, by txid.
 */
private data class TransactionHistory(
  val txids: Set<String>,
  val coinbaseHeights: Map<String, Long?>,
)

private fun List<BdkTransactionDetails>.toTransactionHistory() =
  TransactionHistory(
    txids = map { it.txid }.toSet(),
    coinbaseHeights = filter { it.transaction?.isCoinbase() == true }
      .associate { it.txid to it.confirmationTime?.height }
  )

/**
 * Legacy BDK's transaction binding doesn't expose coinbase status. A coinbase transaction is one
 * with a single input that spends the null outpoint.
 */
private fun BdkTransaction.isCoinbase(): Boolean {
  val outPoint = input().singleOrNull()?.outpoint ?: return false
  return outPoint.txid == NULL_OUTPOINT_TXID && outPoint.vout == UInt.MAX_VALUE
}

private val NULL_OUTPOINT_TXID = "0".repeat(64)
