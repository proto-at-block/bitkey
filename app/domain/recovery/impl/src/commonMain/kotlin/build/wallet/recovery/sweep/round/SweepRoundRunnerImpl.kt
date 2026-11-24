package build.wallet.recovery.sweep.round

import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.metadata.toBdkOutPoint
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.Companion.sweepPriority
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.keybox.Keybox
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.mobilepay.ActiveKeysetChangedError
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClient
import build.wallet.f8e.mobilepay.SignTransactionsResult
import build.wallet.keybox.wallet.AppSpendingWalletProvider
import build.wallet.logging.logError
import build.wallet.logging.logFailure
import build.wallet.logging.logInfo
import build.wallet.logging.logWarn
import build.wallet.recovery.sweep.SweepContext
import build.wallet.recovery.sweep.SweepGenerationContext
import build.wallet.recovery.sweep.SweepGenerator
import build.wallet.recovery.sweep.SweepPsbt
import build.wallet.recovery.sweep.SweepSignaturePlan
import build.wallet.recovery.sweep.history.RecoveryTransaction
import build.wallet.recovery.sweep.history.RecoveryTransactionDao
import build.wallet.recovery.sweep.history.RecoveryTransactionReason
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.getError
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock

@BitkeyInject(AppScope::class)
class SweepRoundRunnerImpl(
  private val sweepRoundDao: SweepRoundDao,
  private val recoveryTransactionDao: RecoveryTransactionDao,
  private val sweepGenerator: SweepGenerator,
  private val mobilePaySigningF8eClient: MobilePaySigningF8eClient,
  private val appSpendingWalletProvider: AppSpendingWalletProvider,
  private val bitcoinWalletService: BitcoinWalletService,
  private val clock: Clock,
) : SweepRoundRunner {
  private val progressState = MutableStateFlow<SweepProgress?>(null)
  override val progress: StateFlow<SweepProgress?> = progressState.asStateFlow()

  // Two runs at once would plan the same coins and reveal two sets of addresses.
  private val runMutex = Mutex()

  override suspend fun runSweep(
    keybox: Keybox,
    sweepContext: SweepContext,
  ): Result<SweepRunOutcome, Error> =
    runMutex.withLock { runSweepLocked(keybox, sweepContext) }

  private suspend fun runSweepLocked(
    keybox: Keybox,
    sweepContext: SweepContext,
  ): Result<SweepRunOutcome, Error> =
    coroutineBinding {
      val run = SweepRun(keybox, sweepContext.recoveryTransactionReason())
      for (pass in 1..MAX_PASSES) {
        var rounds = sweepRoundDao.getRounds(RECOVERY_SWEEP_ID).bind()
        if (rounds.any { it.destinationKeysetId != run.destinationKeysetId }) {
          logInfo { "Sweep rounds pay another keyset; deleting them" }
          sweepRoundDao.deleteSweep(RECOVERY_SWEEP_ID).bind()
          // A finished sweep's rounds stay until its transactions confirm, so a later recovery
          // can find them. Only a transaction left to send means the destination changed mid-sweep.
          if (rounds.any { round -> round.transactions.any { it.isLive() } }) {
            return@coroutineBinding SweepRunOutcome.DestinationChanged
          }
          rounds = emptyList()
        }

        if (resume(run, rounds).bind() == Signing.ActiveKeysetChanged) {
          return@coroutineBinding destinationChanged().bind()
        }

        val psbts = plan(run, sweepContext).bind()
        if (psbts.isEmpty()) return@coroutineBinding finish(run).bind()
        logInfo { "Sweep pass $pass: ${psbts.size} coins to move" }
        saveRound(run, psbts).bind()
      }
      Err(Error("Sweep stopped after $MAX_PASSES passes with coins left")).bind()
    }

  override suspend fun hasUnfinishedRounds(): Result<Boolean, Error> =
    sweepRoundDao.getRounds(RECOVERY_SWEEP_ID).map { rounds ->
      rounds.any { round -> round.w3Round == null && round.transactions.any { it.isLive() } }
    }

  /**
   * Signs and broadcasts the saved transactions of rounds no W3 signs that weren't broadcast. One
   * the server signed is broadcast. One it didn't sign yet goes to it as the same saved PSBT, in
   * pages, so the server returns the same signature and nothing new is signed for the coin. A
   * superseded transaction is never sent or broadcast again, and an unsigned one whose coin a
   * confirmed transaction already spent is never sent.
   */
  private suspend fun resume(
    run: SweepRun,
    rounds: List<SweepRound>,
  ): Result<Signing, Error> =
    coroutineBinding {
      val pending = rounds.filter { it.w3Round == null }.flatMap { round ->
        round.transactions.filter { it.isLive() }.map { round to it }
      }

      pending.forEach { (round, transaction) ->
        val serverSigned = transaction.serverSignedPsbt ?: return@forEach
        broadcast(round.roundNumber, run, transaction, transaction.toPsbt(serverSigned, round.feeRate)).bind()
      }

      val confirmedSpent = confirmedSpentOutPoints()
      val unsigned = pending.filter { (_, transaction) ->
        transaction.serverSignedPsbt == null && transaction.outPoint !in confirmedSpent
      }
      if (unsigned.isEmpty()) return@coroutineBinding Signing.Continue

      val keysets = sweepGenerator.sourceKeysets(run.keybox).bind()
        .associateBy { it.f8eSpendingKeyset.keysetId }
      unsigned
        .groupBy { (round, transaction) -> round.roundNumber to transaction.sourceKeysetId }
        .forEach { (roundAndKeyset, transactions) ->
          val round = transactions.first().first
          val (_, sourceKeysetId) = roundAndKeyset
          val keyset = keysets[sourceKeysetId]
          if (keyset == null) {
            // Without its keyset the transaction can't be signed, and left live it would fail
            // every run. Superseded, it's planned again only if a source keyset still has its coin.
            logError { "No keyset $sourceKeysetId to sign sweep round ${round.roundNumber}; superseding it" }
            transactions.forEach { (_, transaction) ->
              sweepRoundDao.setSuperseded(RECOVERY_SWEEP_ID, round.roundNumber, transaction.txIndex, clock.now()).bind()
            }
            return@forEach
          }
          transactions.map { it.second }.chunked(APP_AND_SERVER_PAGE_SIZE).forEach { page ->
            val appSigned = page.map { transaction ->
              appSign(keyset, transaction.toPsbt(transaction.unsignedPsbt, round.feeRate)).bind()
            }
            val signing = serverSignAndBroadcast(run, round.roundNumber, sourceKeysetId, page.zip(appSigned)).bind()
            if (signing == Signing.ActiveKeysetChanged) return@coroutineBinding signing
            publishProgress(coinsInRound = round.transactions.size).bind()
          }
        }
      Signing.Continue
    }

  /**
   * Plans the coins no saved transaction may be moving. A coin is left out while its latest
   * transaction isn't superseded, whether or not it was saved as broadcast, and for the rest of the
   * run once the server rejects it. A coin whose latest transaction was superseded is planned again
   * to the same address, so whichever of the two confirms pays the same place.
   */
  private suspend fun plan(
    run: SweepRun,
    sweepContext: SweepContext,
  ): Result<List<SweepPsbt>, Error> =
    coroutineBinding {
      val latestByCoin = sweepRoundDao.getRounds(RECOVERY_SWEEP_ID).bind()
        .flatMap { it.transactions }
        .associateBy { it.outPoint }
      val (superseded, live) = latestByCoin.values.partition { it.supersededAt != null }
      val excluded = live.map { it.outPoint }.toSet() + run.notMoved.keys
      val pinned = superseded
        .filter { it.outPoint !in excluded }
        .associate { transaction ->
          transaction.outPoint.toBdkOutPoint() to
            BitcoinAddressInfo(BitcoinAddress(transaction.destinationAddress), transaction.destinationAddressIndex)
        }

      val psbts = sweepGenerator.generateSweep(
        keybox = run.keybox,
        sweepContext = sweepContext,
        context = SweepGenerationContext.Real,
        excludedOutPoints = excluded.map { it.toBdkOutPoint() }.toSet(),
        pinnedAddresses = pinned
      ).bind()
      val notPerCoin = psbts.count { !it.isPerCoin() }
      if (notPerCoin > 0) {
        // The generator reads the per-coin flag on its own, so it can disagree with the caller's.
        Err(Error("The sweep generator built $notPerCoin PSBTs that aren't one per coin")).bind<Nothing>()
      }
      val (appAndServer, other) = psbts.partition { it.signaturePlan == SweepSignaturePlan.AppAndServer }
      if (other.isNotEmpty()) {
        val dropped = other.groupingBy { it.sourceKeyset.f8eSpendingKeyset.keysetId to it.signaturePlan }.eachCount()
        logWarn { "Leaving coins the app and server can't sign out of the sweep, by keyset and plan: $dropped" }
      }
      appAndServer
    }

  /**
   * Saves every transaction of one pass as one round, before any of it is signed, so the addresses
   * the pass revealed are saved with it. The next pass's [resume] signs it in pages.
   */
  private suspend fun saveRound(
    run: SweepRun,
    psbts: List<SweepPsbt>,
  ): Result<Unit, Error> =
    coroutineBinding {
      val roundNumber = (sweepRoundDao.getLatestRound(RECOVERY_SWEEP_ID).bind()?.roundNumber ?: 0) + 1
      sweepRoundDao.saveRound(
        SweepRound(
          sweepId = RECOVERY_SWEEP_ID,
          roundNumber = roundNumber,
          destinationKeysetId = run.destinationKeysetId,
          feeRate = checkNotNull(psbts.first().feeRate) { "A per-coin sweep PSBT has its fee rate." },
          transactions = psbts.mapIndexed { txIndex, psbt -> psbt.toRoundTransaction(txIndex) },
          w3Round = null,
          createdAt = clock.now()
        )
      ).bind()
    }

  /**
   * Nothing is left to plan. Fails if a saved transaction is still waiting on the server: it said
   * neither yes nor no, so the sweep isn't complete. Otherwise publishes the final progress, with
   * the coins still waiting to confirm, deletes the rounds once every coin has settled and
   * completes with the coins the server rejected this run.
   */
  private suspend fun finish(run: SweepRun): Result<SweepRunOutcome, Error> =
    coroutineBinding {
      val rounds = sweepRoundDao.getRounds(RECOVERY_SWEEP_ID).bind()
      val confirmedSpent = confirmedSpentOutPoints()
      // A coin can move another way while its unsigned transaction is saved. Once a confirmed
      // transaction spends it, that transaction is left out here and in [resume].
      val unsigned = rounds.filter { it.w3Round == null }
        .flatMap { it.transactions }
        .count { it.isLive() && it.serverSignedPsbt == null && it.outPoint !in confirmedSpent }
      if (unsigned > 0) {
        Err(Error("The server didn't sign $unsigned sweep transactions")).bind<Nothing>()
      }

      publishProgress(coinsInRound = 0).bind()
      // A coin the server rejected is still unspent, so its rows hold the rounds. That keeps its
      // address saved, and the next run plans it again to the same one.
      if (rounds.isNotEmpty() &&
        canDeleteSweepRounds(
          rounds = rounds,
          activeKeysetId = run.destinationKeysetId,
          nothingLeftToPlan = true,
          confirmedSpentOutPoints = confirmedSpent
        )
      ) {
        logInfo { "Sweep complete; deleting ${rounds.size} saved rounds" }
        sweepRoundDao.deleteSweep(RECOVERY_SWEEP_ID).bind()
      }
      SweepRunOutcome.Complete(
        broadcastTxids = run.broadcastTxids.toSet(),
        coinsNotMoved = run.notMoved.map { (outPoint, code) -> SweepCoinNotMoved(outPoint, code) }
      )
    }

  /**
   * Sends one page of app-signed transactions of round [roundNumber] to the server, then saves and
   * broadcasts what it signs. A transaction it rejects is superseded, and its coin is left out for
   * the rest of the run. Nothing about the rejection is saved, so the next run plans the coin again
   * from the chain. One it didn't process stays saved, so the next pass sends it again.
   */
  private suspend fun serverSignAndBroadcast(
    run: SweepRun,
    roundNumber: Int,
    sourceKeysetId: String,
    signed: List<Pair<SweepRoundTransaction, Psbt>>,
  ): Result<Signing, Error> =
    coroutineBinding {
      val results = mobilePaySigningF8eClient.signTransactions(
        f8eEnvironment = run.keybox.config.f8eEnvironment,
        fullAccountId = run.keybox.fullAccountId,
        keysetId = sourceKeysetId,
        psbts = signed.map { it.second }
      ).getOrElse { error ->
        if (error is ActiveKeysetChangedError) return@coroutineBinding Signing.ActiveKeysetChanged
        Err(error).logFailure { "Failed to get server signatures for sweep round $roundNumber" }.bind()
      }
      val transactions = signed.map { it.first }

      sweepRoundDao.saveServerSignedPsbts(
        sweepId = RECOVERY_SWEEP_ID,
        roundNumber = roundNumber,
        psbts = results.zip(transactions)
          .mapNotNull { (result, transaction) ->
            (result as? SignTransactionsResult.Signed)?.let { transaction.txIndex to it.psbt.base64 }
          }
          .toMap()
      ).bind()

      results.zip(transactions).forEach { (result, transaction) ->
        val txIndex = transaction.txIndex
        when (result) {
          is SignTransactionsResult.Signed -> broadcast(roundNumber, run, transaction, result.psbt).bind()
          is SignTransactionsResult.Rejected -> {
            logWarn { "Server rejected sweep round $roundNumber transaction $txIndex: ${result.code}" }
            run.notMoved[transaction.outPoint] = result.code
            sweepRoundDao.setSuperseded(RECOVERY_SWEEP_ID, roundNumber, txIndex, clock.now()).bind()
          }
          SignTransactionsResult.NotProcessed ->
            logInfo { "Server didn't process sweep round $roundNumber transaction $txIndex; sending it again" }
        }
      }
      Signing.Continue
    }

  /**
   * Broadcasts a server-signed transaction and saves the result:
   * - Broadcast, or the network already has it: saved as broadcast.
   * - Its coin is already spent: settled elsewhere, usually by an earlier broadcast of this same
   *   transaction that has since confirmed. Retention settles it once the coin shows as spent.
   * - A node refused it: saved as superseded, so the next pass plans the coin again to the same
   *   address. That's safe even if an earlier, ambiguous attempt did go out, since both pay the
   *   same address.
   * - Anything else is ambiguous, and the transaction may have gone out. The run fails, and the
   *   next run broadcasts the same transaction again.
   */
  private suspend fun broadcast(
    roundNumber: Int,
    run: SweepRun,
    transaction: SweepRoundTransaction,
    psbt: Psbt,
  ): Result<Unit, Error> =
    coroutineBinding {
      val txIndex = transaction.txIndex
      val error = bitcoinWalletService.broadcast(psbt, sweepPriority()).getError()
      when {
        error == null || error.isAlreadyBroadcast() -> {
          val broadcastAt = clock.now()
          // Before the round, so a transaction the round counts as broadcast is always in the
          // history, which outlives the round.
          recoveryTransactionDao.save(
            listOf(
              RecoveryTransaction(
                txid = transaction.txid,
                sourceKeysetId = transaction.sourceKeysetId,
                destinationKeysetId = run.destinationKeysetId,
                amountSats = transaction.amountSats,
                feeSats = transaction.feeSats,
                broadcastAt = broadcastAt,
                reason = run.reason
              )
            )
          ).bind()
          sweepRoundDao.setBroadcast(RECOVERY_SWEEP_ID, roundNumber, txIndex, broadcastAt).bind()
          run.broadcastTxids += transaction.txid.value
        }
        error.isInputSpent() ->
          logWarn(throwable = error) { "Sweep round $roundNumber transaction $txIndex spends a spent coin" }
        error.isRefusedByNode() -> {
          logWarn(throwable = error) { "A node refused sweep round $roundNumber transaction $txIndex" }
          sweepRoundDao.setSuperseded(RECOVERY_SWEEP_ID, roundNumber, txIndex, clock.now()).bind()
          val refusals = (run.refusals[transaction.outPoint] ?: 0) + 1
          run.refusals[transaction.outPoint] = refusals
          if (refusals >= MAX_NODE_REFUSALS) run.notMoved[transaction.outPoint] = NODE_REFUSED_CODE
        }
        else -> Err(error)
          .logFailure { "Failed to broadcast sweep round $roundNumber transaction $txIndex" }
          .bind()
      }
    }

  private suspend fun appSign(
    keyset: SpendingKeyset,
    psbt: Psbt,
  ): Result<Psbt, Error> =
    coroutineBinding {
      appSpendingWalletProvider.getSpendingWallet(keyset)
        .mapError { Error("Failed to get the source wallet.", it) }
        .bind()
        .signPsbt(psbt)
        .mapError { Error("Failed to add the app signature.", it) }
        .bind()
    }

  /**
   * The server's active keyset changed mid-sweep. Drops the rounds that broadcast nothing, so
   * nothing more is sent toward the old destination. Rounds with a broadcast transaction stay
   * until retention sees the destination change.
   */
  private suspend fun destinationChanged(): Result<SweepRunOutcome, Error> =
    coroutineBinding {
      sweepRoundDao.getRounds(RECOVERY_SWEEP_ID).bind()
        .filter { round -> round.transactions.all { it.broadcastAt == null } }
        .forEach { sweepRoundDao.deleteRound(RECOVERY_SWEEP_ID, it.roundNumber).bind() }
      SweepRunOutcome.DestinationChanged
    }

  private suspend fun publishProgress(coinsInRound: Int): Result<Unit, Error> =
    coroutineBinding {
      val rounds = sweepRoundDao.getRounds(RECOVERY_SWEEP_ID).bind()
      val transactions = rounds.flatMap { it.transactions }
      // A coin whose latest transaction the server signed may still be moving even if it isn't saved
      // as broadcast: an earlier, ambiguous broadcast of it may have gone out. That's a coin
      // superseded with no replacement built, or one whose broadcast was told its coin is spent.
      val mayBeMoving = transactions.associateBy { it.outPoint }.values
        .filter { it.broadcastAt != null || it.serverSignedPsbt != null }
        .map { it.outPoint }
        .toSet()
      progressState.value = SweepProgress(
        roundsBroadcast = rounds.count { round -> round.transactions.any { it.broadcastAt != null } },
        coinsBroadcast = transactions.filter { it.broadcastAt != null }.map { it.outPoint }.toSet().size,
        coinsWaitingToConfirm = (mayBeMoving - confirmedSpentOutPoints()).size,
        coinsInRound = coinsInRound
      )
    }

  /**
   * Coins spent by a confirmed transaction of the active wallet. Every sweep transaction pays the
   * active wallet, so these are the coins that have moved for good.
   */
  private fun confirmedSpentOutPoints(): Set<WalletUtxoOutPoint> =
    bitcoinWalletService.transactionsData().value?.transactions.orEmpty()
      .filter { it.confirmationStatus is Confirmed }
      .flatMap { transaction -> transaction.inputs.map { it.outpoint.toWalletUtxoOutPoint() } }
      .toSet()

  /** Whether the transaction can still be sent or broadcast. */
  private fun SweepRoundTransaction.isLive() = broadcastAt == null && supersededAt == null

  private fun SweepContext.recoveryTransactionReason() =
    when (this) {
      is SweepContext.Recovery -> RecoveryTransactionReason.RECOVERY
      SweepContext.InactiveWallet, is SweepContext.InactiveHardware -> RecoveryTransactionReason.PROMPT
      SweepContext.PrivateWalletMigration -> RecoveryTransactionReason.MIGRATION
      is SweepContext.W3Upgrade -> RecoveryTransactionReason.UPGRADE
    }

  /** What one run has done so far. */
  private class SweepRun(
    val keybox: Keybox,
    /** Why the run moves coins, saved with each transaction it broadcasts. */
    val reason: RecoveryTransactionReason,
  ) {
    val destinationKeysetId = keybox.activeSpendingKeyset.f8eSpendingKeyset.keysetId
    val broadcastTxids = mutableSetOf<String>()

    /**
     * Coins the server rejected this run, with their codes, and coins a node refused
     * [MAX_NODE_REFUSALS] times, with [NODE_REFUSED_CODE]. They aren't planned again this run.
     */
    val notMoved = linkedMapOf<WalletUtxoOutPoint, String>()

    /** How many times a node refused each coin's transaction this run. */
    val refusals = mutableMapOf<WalletUtxoOutPoint, Int>()
  }

  private enum class Signing { Continue, ActiveKeysetChanged }

  private companion object {
    /** Passes before giving up, in case a coin keeps coming back. */
    const val MAX_PASSES = 10

    /**
     * Node refusals of one coin before it's left out for the rest of the run. One retry covers a
     * conflict with an earlier broadcast of it, which the next scan sees as a spend.
     */
    const val MAX_NODE_REFUSALS = 2

    /** The [SweepCoinNotMoved.code] of a coin a node kept refusing. */
    const val NODE_REFUSED_CODE = "REFUSED_BY_NODE"

    /**
     * PSBTs per server page. 10 rather than the route's 50 until the server checks legacy sweep
     * outputs faster: at about 2 s per PSBT, pages of 20 ran past the app's 60 s timeout.
     */
    const val APP_AND_SERVER_PAGE_SIZE = 10
  }
}
