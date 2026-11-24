package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkIO
import build.wallet.bdk.bindings.BdkScript
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.bdk.*
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimator
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.metadata.FrozenOutPointsReader
import build.wallet.bitcoin.transactions.*
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.catchingResult
import build.wallet.coroutines.flow.launchTicker
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.logging.LogLevel.Warn
import build.wallet.logging.logFailure
import build.wallet.logging.logWarn
import build.wallet.money.BitcoinMoney
import build.wallet.platform.app.AppSessionManager
import com.github.michaelbull.result.*
import com.github.michaelbull.result.coroutines.coroutineBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
import okio.ByteString.Companion.toByteString
import uniffi.bdk.*
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import uniffi.bdk.Address as BdkV2Address
import uniffi.bdk.Psbt as BdkV2Psbt
import uniffi.bdk.Script as BdkV2Script
import uniffi.bdk.Wallet as BdkV2Wallet

@Suppress("LargeClass")
class SpendingWalletV2Impl(
  override val identifier: String,
  override val networkType: BitcoinNetworkType,
  private val bdkWallet: BdkV2Wallet,
  private val persister: Persister,
  private val appSessionManager: AppSessionManager,
  private val bdkTransactionMapperV2: BdkTransactionMapperV2,
  private val bdkWalletSyncerV2: BdkWalletSyncerV2,
  private val bdk2InitialSyncCompletionDao: Bdk2InitialSyncCompletionDao,
  bdk2ReservedChangeDao: Bdk2ReservedChangeDao,
  private val syncContext: CoroutineContext = Dispatchers.IO,
  private val bitcoinFeeRateEstimator: BitcoinFeeRateEstimator,
  private val walletDescriptor: WalletDescriptor,
  private val feeBumpVerifier: FeeBumpVerifier,
  private val speedUpVerificationFeatureFlag: SpeedUpVerificationFeatureFlag,
  frozenOutPointsReader: FrozenOutPointsReader,
) : SpendingWallet {
  private val frozenUtxoGuard = Bdk2FrozenUtxoGuard(bdkWallet, frozenOutPointsReader)

  /**
   * Serializes syncs so that callers waiting behind an initial full scan see its completion
   * marker and run an incremental sync, rather than each running another full scan.
   */
  private val syncMutex = Mutex()
  private val changeIndexTracker =
    Bdk2ChangeIndexTracker(identifier, bdkWallet, persister, bdk2ReservedChangeDao)

  /**
   * Full scans never overlap, so the one running, or else the next to start, is number
   * `fullScansFinished + 1`. A [fullScan] request is satisfied by that scan, so overlapping
   * requests share one. Written only under [syncMutex], but read without it so a request knows
   * which scan satisfies it before it waits.
   */
  private val fullScansFinished = MutableStateFlow(0L)
  private var lastSuccessfulFullScan = 0L // Guarded by syncMutex.

  private val balanceState = MutableStateFlow<BitcoinBalance?>(null)
  private val transactionsState = MutableStateFlow<List<BitcoinTransaction>?>(null)
  private val unspentOutputsState = MutableStateFlow<List<BdkUtxo>?>(null)
  private val coinbaseTracker =
    Bdk2CoinbaseTracker(bdkWallet, bdkTransactionMapperV2, unspentOutputsState)
  private val initialSyncStatusState = MutableStateFlow<WalletInitialSyncStatus>(
    WalletInitialSyncStatus.NotRequired
  )
  private var hasCompletedBdk2InitialSyncInMemory = false

  override suspend fun initializeBalanceAndTransactions() {
    if (!hasCompletedBdk2InitialSync()) {
      initialSyncStatusState.value = WalletInitialSyncStatus.Syncing
      return
    }

    initialSyncStatusState.value = WalletInitialSyncStatus.NotRequired
    if (!hasCompletedInitialSync()) {
      return
    }

    loadBalanceAndTransactionsBestEffort()
  }

  override suspend fun sync(): Result<Unit, Error> =
    sync(forceFullScan = false, lookahead = BdkWalletSyncerV2.PERIODIC_SYNC_LOOKAHEAD)

  override suspend fun syncWithWideLookahead(): Result<Unit, Error> =
    sync(forceFullScan = false, lookahead = BdkWalletSyncerV2.WIDE_SYNC_LOOKAHEAD)

  override suspend fun fullScan(): Result<Unit, Error> {
    val satisfiedBy = fullScansFinished.value + 1
    return withContext(syncContext) {
      syncMutex.withLock {
        // Joining a scan that was already running can miss a payment made in the seconds between
        // that scan starting and this request. The next full scan finds it.
        if (lastSuccessfulFullScan >= satisfiedBy) {
          Ok(Unit)
        } else {
          syncLocked(forceFullScan = true, lookahead = BdkWalletSyncerV2.PERIODIC_SYNC_LOOKAHEAD)
        }
      }
    }
  }

  private suspend fun sync(
    forceFullScan: Boolean,
    lookahead: UInt,
  ): Result<Unit, Error> {
    return withContext(syncContext) {
      syncMutex.withLock {
        syncLocked(forceFullScan, lookahead)
      }
    }
  }

  private suspend fun syncLocked(
    forceFullScan: Boolean,
    lookahead: UInt,
  ): Result<Unit, Error> {
    val isInitialSyncRequired = !hasCompletedBdk2InitialSync()
    if (isInitialSyncRequired) {
      initialSyncStatusState.value = WalletInitialSyncStatus.Syncing
    }

    // An existing checkpoint doesn't mean the database is current: it may be left over from an
    // earlier BDK2 session, after which legacy BDK used addresses this database never revealed.
    // Only a full scan discovers those, so require one until the completion marker is written.
    val isFullScan = forceFullScan || isInitialSyncRequired
    val fullScanNumber = if (isFullScan) fullScansFinished.value + 1 else null

    val syncResult = coroutineBinding {
      bdkWalletSyncerV2.sync(
        bdkWallet = bdkWallet,
        persister = persister,
        networkType = networkType,
        forceFullScan = isFullScan,
        lookahead = lookahead
      )
        .mapError { SpendingWalletV2Error.SyncFailed(it) }
        .bind()

      readBalanceAndTransactions()
        .bind()
        .also { walletData ->
          if (isInitialSyncRequired) {
            walletData.validateForInitialSync()
              .bind()

            markBdk2InitialSyncCompleteBestEffort()
          }

          walletData.publish()
          initialSyncStatusState.value = WalletInitialSyncStatus.NotRequired
        }
      Unit
    }

    if (syncResult.isErr && isInitialSyncRequired) {
      initialSyncStatusState.value = WalletInitialSyncStatus.Failed(syncResult.error)
    }
    fullScanNumber?.let {
      if (syncResult.isOk) lastSuccessfulFullScan = it
      // Requests from now on need a scan that starts after this one.
      fullScansFinished.value = it
    }

    return syncResult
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
    return catchingResult {
      val addressInfo = bdkWallet.revealNextAddress(KeychainKind.EXTERNAL)
      bdkWallet.persist(persister)
      BitcoinAddress(addressInfo.address.toString())
    }.mapError { SpendingWalletV2Error.AddressGenerationFailed(it) }
      .logFailure { "BDK2 address retrieval failed (operation=new)" }
  }

  override suspend fun getNewAddressInfo(): Result<BitcoinAddressInfo, Error> {
    return catchingResult {
      val addressInfo = bdkWallet.revealNextAddress(KeychainKind.EXTERNAL)
      bdkWallet.persist(persister)
      BitcoinAddressInfo(
        address = BitcoinAddress(addressInfo.address.toString()),
        index = addressInfo.index
      )
    }.mapError { SpendingWalletV2Error.AddressGenerationFailed(it) }
      .logFailure { "BDK2 address retrieval failed (operation=new_with_index)" }
  }

  override suspend fun peekAddress(index: UInt): Result<BitcoinAddress, Error> {
    return catchingResult {
      val addressInfo = bdkWallet.peekAddress(KeychainKind.EXTERNAL, index)
      BitcoinAddress(addressInfo.address.toString())
    }.mapError { SpendingWalletV2Error.AddressPeekFailed(index, it) }
      .logFailure { "BDK2 address retrieval failed (operation=peek)" }
  }

  override suspend fun revealAddress(index: UInt): Result<BitcoinAddress, Error> {
    return catchingResult {
      val newlyRevealed = bdkWallet.revealAddressesTo(KeychainKind.EXTERNAL, index)
      if (newlyRevealed.isNotEmpty()) {
        bdkWallet.persist(persister)
      }
      val addressInfo = bdkWallet.peekAddress(KeychainKind.EXTERNAL, index)
      BitcoinAddress(addressInfo.address.toString())
    }.mapError { SpendingWalletV2Error.AddressRevealFailed(index, it) }
      .logFailure { "BDK2 address retrieval failed (operation=reveal)" }
  }

  // TODO: rename this to nextUnused when we remove legacy bdk impl
  override suspend fun getLastUnusedAddress(): Result<BitcoinAddress, Error> {
    return catchingResult {
      val addressInfo = bdkWallet.nextUnusedAddress(KeychainKind.EXTERNAL)
      bdkWallet.persist(persister)
      BitcoinAddress(addressInfo.address.toString())
    }.mapError { SpendingWalletV2Error.LastUnusedAddressFailed(it) }
      .logFailure { "BDK2 address retrieval failed (operation=last_unused)" }
  }

  override suspend fun isMine(address: BitcoinAddress): Result<Boolean, Error> {
    return catchingResult {
      val bdkAddress = BdkV2Address(address.address, networkType.bdkNetworkV2)
      bdkWallet.isMine(bdkAddress.scriptPubkey())
    }.mapError { SpendingWalletV2Error.IsMineCheckFailed(it) }
  }

  override suspend fun isMine(scriptPubKey: BdkScript): Result<Boolean, Error> {
    return catchingResult {
      val script = BdkV2Script(scriptPubKey.rawOutputScript.toUByteArray().toByteArray())
      bdkWallet.isMine(script)
    }.mapError { SpendingWalletV2Error.IsMineCheckFailed(it) }
  }

  override fun balance(): Flow<BitcoinBalance> = balanceState.filterNotNull()

  override fun transactions(): Flow<List<BitcoinTransaction>> = transactionsState.filterNotNull()

  override fun unspentOutputs(): Flow<List<BdkUtxo>> = unspentOutputsState.filterNotNull()

  override fun initialSyncStatus(): Flow<WalletInitialSyncStatus> = initialSyncStatusState

  // TODO(W-15850): Migrate callers to use createSignedPsbt() instead.
  //  BitcoinTransactionFeeEstimatorImpl and isBalanceSpendable() still use this legacy API.
  //  Blocks all send operations when BDK2 is enabled.
  override suspend fun createPsbt(
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    feePolicy: FeePolicy,
    coinSelectionStrategy: CoinSelectionStrategy,
  ): Result<Psbt, Throwable> =
    withContext(Dispatchers.BdkIO) {
      validateFeePolicy(feePolicy)?.let { return@withContext Err(it) }
      changeIndexTracker.restore()

      // Frozen inputs are rejected first: the check doesn't read the wallet.
      val unspendable = frozenUtxoGuard.unspendableFor(coinSelectionStrategy)
        .getOrElse { return@withContext Err(it) }
      coinbaseTracker.immatureSelectionError(coinSelectionStrategy)?.let { return@withContext Err(it) }

      val bdkAddress = catchingResult {
        BdkV2Address(recipientAddress.address, networkType.bdkNetworkV2)
      }.getOrElse {
        return@withContext Err(it.toBdkError())
      }

      val bdkPsbt = catchingResult {
        TxBuilder()
          .feePolicy(feePolicy)
          .sendTo(bdkAddress.scriptPubkey(), amount)
          .coinSelectionStrategy(coinSelectionStrategy)
          .unspendable(unspendable)
          .setExactSequence(RBF_SEQUENCE)
          .finish(bdkWallet)
      }.getOrElse {
        return@withContext Err(it.toBdkError())
      }
      changeIndexTracker.release(bdkPsbt)
      frozenUtxoGuard.checkBuilt(coinSelectionStrategy, bdkPsbt)
        .getOrElse { return@withContext Err(it) }

      catchingResult {
        bdkWallet.persist(persister)
      }.getOrElse {
        return@withContext Err(SpendingWalletV2Error.PersistFailed(it))
      }

      catchingResult {
        bdkPsbt.toPsbt(bdkWallet)
      }.getOrElse {
        return@withContext Err(it.toPsbtConversionError())
      }.let { Ok(it) }
    }

  override suspend fun signPsbt(psbt: Psbt): Result<Psbt, Throwable> =
    withContext(Dispatchers.BdkIO) {
      val bdkPsbt = catchingResult {
        BdkV2Psbt(psbt.base64)
      }.getOrElse {
        return@withContext Err(SpendingWalletV2Error.PsbtSigningFailed(it))
      }

      catchingResult {
        bdkWallet.sign(bdkPsbt)
      }.getOrElse {
        return@withContext Err(SpendingWalletV2Error.PsbtSigningFailed(it))
      }

      // Preserve amountSats and fee from the input PSBT since those don't change during signing.
      // Only update base64 (with signatures), id (txid changes with signatures), and vsize
      // (can change for non-SegWit inputs where signatures go in scriptSig, not witness).
      // We intentionally do NOT call toPsbt() here because toPsbt() calls isMine() to calculate
      // amountSats, and this wallet may have different keys than the wallet that created the PSBT
      // (e.g., fake hardware wallet for testing).
      catchingResult {
        val tx = bdkPsbt.extractTx()
        psbt.copy(
          id = tx.computeTxid().toString(),
          base64 = bdkPsbt.serialize(),
          vsize = tx.vsize().toLong(),
          inputs = tx.input().map { it.toBdkTxIn() }.toSet(),
          outputs = tx.output().map { it.toBdkTxOut() }.toSet(),
          numOfInputs = tx.input().size
        )
      }.getOrElse {
        return@withContext Err(SpendingWalletV2Error.PsbtSigningFailed(it))
      }.let { Ok(it) }
    }.logFailure { "BDK2 PSBT signing failed" }

  override suspend fun createSignedPsbt(
    constructionType: PsbtConstructionMethod,
  ): Result<Psbt, Throwable> {
    val method = constructionType.psbtLogLabel()
    changeIndexTracker.restore()
    val result = when (constructionType) {
      is PsbtConstructionMethod.Regular -> createRegularPsbt(constructionType)
      is PsbtConstructionMethod.DrainAllFromUtxos -> createDrainFromUtxosPsbt(constructionType)
      is PsbtConstructionMethod.FeeBump -> createFeeBumpPsbt(constructionType)
      is PsbtConstructionMethod.FeeBumpWithDrain -> createFeeBumpWithDrainPsbt(constructionType)
      is PsbtConstructionMethod.Cpfp -> createCpfpPsbt(constructionType)
    }
    logPsbtCreationFailureIfNeeded(method, result)
    return result
  }

  override suspend fun reserveChange(psbt: Psbt): Result<Unit, Error> =
    changeIndexTracker.reserve(psbt)

  override suspend fun recordBroadcastTransaction(
    psbt: Psbt,
    broadcastTime: Instant,
  ): Result<Unit, Error> = changeIndexTracker.recordBroadcast(psbt, broadcastTime)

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
        feePolicy = FeePolicy.Rate(feeRate),
        // Frozen coins are still the customer's funds.
        coinSelectionStrategy = CoinSelectionStrategy.IncludeFrozen
      ).mapError { it as Error }
        .recoverIf(
          predicate = { it is BdkError.InsufficientFunds },
          transform = { false }
        ).map { true }
        .bind()
    }

  private fun hasCompletedInitialSync(): Boolean =
    catchingResult { bdkWallet.latestCheckpoint().height > 0u }
      .logFailure(logLevel = Warn) { "BDK2 checkpoint retrieval failed" }
      .getOr(false)

  private suspend fun hasCompletedBdk2InitialSync(): Boolean =
    hasCompletedBdk2InitialSyncInMemory ||
      bdk2InitialSyncCompletionDao.isComplete(identifier)
        .logFailure(logLevel = Warn) { "BDK2 initial sync completion lookup failed" }
        .getOr(false)

  private suspend fun markBdk2InitialSyncCompleteBestEffort() {
    hasCompletedBdk2InitialSyncInMemory = true
    bdk2InitialSyncCompletionDao.markComplete(identifier)
      .logFailure(logLevel = Warn) { "BDK2 initial sync completion marker write failed" }
  }

  private suspend fun loadBalanceAndTransactionsBestEffort() {
    getBalance().onSuccess { balanceState.value = it }
    getTransactions().onSuccess { transactionsState.value = it }
    getUnspentOutputs().onSuccess { unspentOutputsState.value = it }
  }

  private suspend fun readBalanceAndTransactions(): Result<WalletData, Error> =
    coroutineBinding {
      val transactions = getTransactions().bind()
      val balance = getBalance().bind()
      val unspentOutputs = getUnspentOutputs().bind()

      WalletData(
        balance = balance,
        transactions = transactions,
        unspentOutputs = unspentOutputs
      )
    }

  private fun getBalance(): Result<BitcoinBalance, Error> {
    return catchingResult {
      val balance = bdkWallet.balance()
      BitcoinBalance(
        immature = BitcoinMoney.sats(balance.immature.toSat().toLong()),
        trustedPending = BitcoinMoney.sats(balance.trustedPending.toSat().toLong()),
        untrustedPending = BitcoinMoney.sats(balance.untrustedPending.toSat().toLong()),
        confirmed = BitcoinMoney.sats(balance.confirmed.toSat().toLong()),
        spendable = BitcoinMoney.sats(balance.trustedSpendable.toSat().toLong()),
        total = BitcoinMoney.sats(balance.total.toSat().toLong())
      )
    }.mapError { SpendingWalletV2Error.BalanceRetrievalFailed(it) }
      .logFailure { "BDK2 balance retrieval failed" }
  }

  private suspend fun getTransactions(): Result<List<BitcoinTransaction>, SpendingWalletV2Error> {
    return catchingResult {
      bdkWallet.transactions().also(coinbaseTracker::recordHistory).map { canonicalTx ->
        // Get full TxDetails which includes sent/received amounts
        val txid = canonicalTx.transaction.computeTxid()
        val txDetails = bdkWallet.txDetails(txid)
          ?: bdkWallet.txDetailsFromCanonicalTx(canonicalTx, txid)
        bdkTransactionMapperV2.createTransaction(
          txDetails = txDetails,
          wallet = bdkWallet,
          networkType = networkType
        )
      }
    }.mapError { SpendingWalletV2Error.TransactionsRetrievalFailed(it) }
      .logFailure { "BDK2 transactions retrieval failed" }
  }

  /**
   * Reads UTXOs, using the history collected by [getTransactions] to mark coinbase outputs. When
   * that isn't available or doesn't include every UTXO's transaction, the history is read again
   * after the UTXOs.
   */
  private fun getUnspentOutputs(): Result<List<BdkUtxo>, SpendingWalletV2Error> {
    return catchingResult {
      coinbaseTracker.createUtxos(bdkWallet.listUnspent())
    }.mapError { SpendingWalletV2Error.UnspentOutputsRetrievalFailed(it) }
      .logFailure { "BDK2 UTXO retrieval failed" }
  }

  private data class WalletData(
    val balance: BitcoinBalance,
    val transactions: List<BitcoinTransaction>,
    val unspentOutputs: List<BdkUtxo>,
  )

  private fun WalletData.validateForInitialSync(): Result<Unit, SpendingWalletV2Error> {
    if (balance.total.isPositive && transactions.isEmpty()) {
      logWarn { "BDK2 initial sync returned balance without transaction history" }
      return Err(SpendingWalletV2Error.InitialSyncDataIncomplete)
    }

    return Ok(Unit)
  }

  private fun WalletData.publish() {
    transactionsState.value = transactions
    balanceState.value = balance
    unspentOutputsState.value = unspentOutputs
  }

  /**
   * Creates a signed PSBT for a regular send transaction.
   * Supports both exact amount sends and send-all (drain wallet) operations.
   */
  private suspend fun createRegularPsbt(
    constructionType: PsbtConstructionMethod.Regular,
  ): Result<Psbt, Throwable> =
    withContext(Dispatchers.BdkIO) {
      validateFeePolicy(constructionType.feePolicy)?.let { return@withContext Err(it) }
      val unspendable = frozenUtxoGuard.unspendableFor(constructionType.coinSelectionStrategy)
        .getOrElse { return@withContext Err(it) }
      coinbaseTracker.immatureSelectionError(constructionType)?.let { return@withContext Err(it) }
      val bdkAddress = BdkV2Address(constructionType.recipientAddress.address, networkType.bdkNetworkV2)

      val bdkPsbt = catchingResult {
        TxBuilder()
          .feePolicy(constructionType.feePolicy)
          .sendTo(bdkAddress.scriptPubkey(), constructionType.amount)
          .coinSelectionStrategy(constructionType.coinSelectionStrategy)
          .unspendable(unspendable)
          .setExactSequence(RBF_SEQUENCE)
          .finish(bdkWallet)
      }.getOrElse {
        return@withContext Err(it.toBdkError())
      }
      changeIndexTracker.release(bdkPsbt)
      frozenUtxoGuard.checkBuilt(constructionType.coinSelectionStrategy, bdkPsbt)
        .getOrElse { return@withContext Err(it) }

      persistSignAndFinalize(bdkPsbt)
    }

  /**
   * Creates a signed PSBT that drains specific UTXOs to a recipient address.
   * Used for UTXO consolidation.
   */
  private suspend fun createDrainFromUtxosPsbt(
    constructionType: PsbtConstructionMethod.DrainAllFromUtxos,
  ): Result<Psbt, Throwable> =
    withContext(Dispatchers.BdkIO) {
      validateFeePolicy(constructionType.feePolicy)?.let { return@withContext Err(it) }
      if (!constructionType.includeFrozen) {
        frozenUtxoGuard.checkNotFrozen(constructionType.utxos.map { it.outPoint })
          .getOrElse { return@withContext Err(it) }
      }
      coinbaseTracker.immatureSelectionError(constructionType)?.let { return@withContext Err(it) }
      val bdkAddress = BdkV2Address(constructionType.recipientAddress.address, networkType.bdkNetworkV2)

      val bdkPsbt = catchingResult {
        TxBuilder()
          .drainWallet()
          .drainTo(bdkAddress.scriptPubkey())
          .feePolicy(constructionType.feePolicy)
          .selectOnlyUtxos(constructionType.utxos)
          .setExactSequence(RBF_SEQUENCE)
          .finish(bdkWallet)
      }.getOrElse {
        return@withContext Err(it.toBdkError())
      }
      // Check again right before signing, as regular sends do, in case a freeze landed meanwhile.
      if (!constructionType.includeFrozen) {
        frozenUtxoGuard.checkNotFrozen(constructionType.utxos.map { it.outPoint })
          .getOrElse { return@withContext Err(it) }
      }

      persistSignAndFinalize(bdkPsbt)
    }

  /**
   * Creates a signed PSBT that bumps the fee of an existing transaction.
   */
  private suspend fun createFeeBumpPsbt(
    constructionType: PsbtConstructionMethod.FeeBump,
  ): Result<Psbt, Throwable> =
    withContext(Dispatchers.BdkIO) {
      val requestedSatsPerVb = constructionType.feeRate.satsPerVByte
      if (!requestedSatsPerVb.isFinite() || requestedSatsPerVb <= 0f) {
        return@withContext Err(SpendingWalletV2Error.InvalidFeeRate(requestedSatsPerVb))
      }

      val bdkFeeRate = constructionType.feeRate.toBdkV2FeeRate()

      val bdkPsbt = catchingResult {
        val txid = Txid.fromString(constructionType.txid)
        BumpFeeTxBuilder(txid, bdkFeeRate)
          .setExactSequence(RBF_SEQUENCE)
          .finish(bdkWallet)
      }.getOrElse {
        return@withContext Err(it.toBdkError())
      }
      // BDK drops the original transaction's change output and picks a new change index, so an
      // abandoned speed-up would use one up just like an unbroadcast send.
      changeIndexTracker.release(bdkPsbt)

      frozenUtxoGuard.checkFeeBump(Txid.fromString(constructionType.txid), bdkPsbt)
        .getOrElse { return@withContext Err(it) }
      verifyFeeBump(constructionType.txid, bdkPsbt)
        .getOrElse { return@withContext Err(it) }

      persistSignAndFinalize(bdkPsbt)
    }

  /**
   * Creates a fee-bumped PSBT with output shrinking using BumpFeeTxBuilder.drainTo().
   *
   * Used for sweeps and single-UTXO consolidations where the standard fee bump
   * cannot add inputs to cover the fee increase. Instead, the output amount is reduced.
   */
  private suspend fun createFeeBumpWithDrainPsbt(
    constructionType: PsbtConstructionMethod.FeeBumpWithDrain,
  ): Result<Psbt, Throwable> =
    withContext(Dispatchers.BdkIO) {
      val requestedSatsPerVb = constructionType.feeRate.satsPerVByte
      if (!requestedSatsPerVb.isFinite() || requestedSatsPerVb <= 0f) {
        return@withContext Err(SpendingWalletV2Error.InvalidFeeRate(requestedSatsPerVb))
      }

      val bdkPsbt = catchingResult {
        val txid = Txid.fromString(constructionType.txid)
        val drainScript = constructionType.drainToScript.toBdkV2Script()
        // Preserve an RBF-signaling nSequence from the original tx to avoid breaking CSV semantics.
        // Fallback to the standard RBF sequence if none are found.
        val rbfSequence = bdkWallet.getTx(txid)
          ?.transaction
          ?.input()
          ?.map { it.sequence }
          ?.filter { it < BIP125_SEQUENCE_SIGNAL_THRESHOLD }
          ?.minOrNull()
        val builder = BumpFeeTxBuilder(txid, constructionType.feeRate.toBdkV2FeeRate())
        val builderWithSequence = if (rbfSequence != null) {
          builder.setExactSequence(rbfSequence)
        } else {
          logWarn { "FeeBumpWithDrain: no RBF-signaling input sequence found, using default RBF sequence" }
          builder.setExactSequence(RBF_SEQUENCE)
        }
        builderWithSequence
          .drainTo(drainScript)
          .finish(bdkWallet)
      }.getOrElse {
        return@withContext Err(it.toBdkError())
      }

      frozenUtxoGuard.checkFeeBump(Txid.fromString(constructionType.txid), bdkPsbt)
        .getOrElse { return@withContext Err(it) }
      verifyFeeBump(constructionType.txid, bdkPsbt)
        .getOrElse { return@withContext Err(it) }

      persistSignAndFinalize(bdkPsbt)
    }

  /**
   * Creates a signed CPFP PSBT that spends a single UTXO and drains to a recipient address.
   */
  private suspend fun createCpfpPsbt(
    constructionType: PsbtConstructionMethod.Cpfp,
  ): Result<Psbt, Throwable> =
    withContext(Dispatchers.BdkIO) {
      coroutineBinding {
        validateFeePolicy(constructionType.feePolicy)?.let { Err(it).bind<Psbt>() }
        frozenUtxoGuard.checkNotFrozen(listOf(constructionType.utxoOutpoint)).bind()

        val bdkAddress = catchingResult {
          BdkV2Address(constructionType.recipientAddress.address, networkType.bdkNetworkV2)
        }.mapError { it.toBdkError() }.bind()

        val bdkPsbt = catchingResult {
          TxBuilder()
            .addUtxo(constructionType.utxoOutpoint.toOutPoint())
            .manuallySelectedOnly()
            .drainWallet()
            .drainTo(bdkAddress.scriptPubkey())
            .feePolicy(constructionType.feePolicy)
            .setExactSequence(RBF_SEQUENCE)
            .finish(bdkWallet)
        }.mapError { it.toBdkError() }.bind()
        // Check again right before signing, as regular sends do, in case a freeze landed meanwhile.
        frozenUtxoGuard.checkNotFrozen(listOf(constructionType.utxoOutpoint)).bind()

        persistSignAndFinalize(bdkPsbt).bind()
      }
    }

  /**
   * Checks a fee bump BDK built before the wallet persists or signs it, so that Speed Up only
   * signs a replacement for an original this wallet signed. Skipped unless
   * [SpeedUpVerificationFeatureFlag] is enabled. See [FeeBumpVerifier].
   */
  private fun verifyFeeBump(
    originalTxid: String,
    replacement: BdkV2Psbt,
  ): Result<Unit, Throwable> {
    if (!speedUpVerificationFeatureFlag.isEnabled()) return Ok(Unit)

    val verification = catchingResult {
      val original = bdkWallet.getTx(Txid.fromString(originalTxid))?.transaction
        ?: error("original is not in the wallet")
      val parents = original.input()
        .map { it.previousOutput.txid }
        .distinctBy { it.toString() }
        .mapNotNull { bdkWallet.getTx(it)?.transaction }

      val request = FeeBumpVerificationRequest(
        originalTxid = originalTxid,
        originalTx = original.serialize().toByteString(),
        parentTxs = parents.map { it.serialize().toByteString() },
        walletDescriptor = walletDescriptor,
        replacementPsbt = replacement.serialize()
      )
      feeBumpVerifier.verify(request)
    }.getOrElse {
      return Err(FeeBumpVerificationError(FeeBumpRejection.EvidenceUnavailable))
    }

    return when (verification) {
      FeeBumpVerification.Approved -> Ok(Unit)
      is FeeBumpVerification.Rejected -> Err(FeeBumpVerificationError(verification.reason))
    }
  }

  /**
   * Persists wallet state, signs the PSBT, and converts to our Psbt type.
   * Common finalization logic shared by all PSBT creation methods.
   *
   * This function owns its dispatcher to ensure blocking I/O runs on the correct thread,
   * regardless of how callers invoke it.
   */
  private suspend fun persistSignAndFinalize(bdkPsbt: BdkV2Psbt): Result<Psbt, Throwable> =
    withContext(Dispatchers.BdkIO) {
      catchingResult {
        bdkWallet.persist(persister)
      }.getOrElse {
        return@withContext Err(SpendingWalletV2Error.PersistFailed(it))
      }

      catchingResult {
        bdkWallet.sign(bdkPsbt)
      }.getOrElse {
        return@withContext Err(it.toBdkError())
      }

      catchingResult {
        bdkPsbt.toPsbt(bdkWallet)
      }.getOrElse {
        return@withContext Err(it.toPsbtConversionError())
      }.let { Ok(it) }
    }
}
