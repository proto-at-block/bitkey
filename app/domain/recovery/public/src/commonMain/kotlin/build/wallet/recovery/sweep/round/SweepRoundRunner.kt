package build.wallet.recovery.sweep.round

import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitkey.keybox.Keybox
import build.wallet.recovery.sweep.SweepContext
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.StateFlow

/**
 * Runs a sweep one transaction per coin, in rounds. Each round is saved as a [SweepRound] before
 * it's signed, so a sweep the app stops in the middle of carries on from its saved rounds on the
 * next run instead of signing anything again.
 *
 * It only moves the coins the app and server sign, since those need no hardware tap.
 */
interface SweepRoundRunner {
  /** Where the current run stands, or null before the first run. */
  val progress: StateFlow<SweepProgress?>

  /**
   * Finishes the saved rounds, then plans, saves, signs and broadcasts one round per pass, planning
   * again from the chain after every round, until no coin can move.
   *
   * Fails when a pass ends with a saved transaction the server hasn't signed or refused, so the
   * caller shows the failure with a retry. A run never reports [SweepRunOutcome.Complete] while a
   * coin is still waiting on the server.
   *
   * Saved rounds an earlier recovery finished stay until their transactions confirm. When they pay
   * another keyset, the run deletes them and sweeps to the active keyset.
   */
  suspend fun runSweep(
    keybox: Keybox,
    sweepContext: SweepContext,
  ): Result<SweepRunOutcome, Error>

  /**
   * Whether a saved round has a transaction that wasn't broadcast or superseded. A run finishes
   * those even when nothing new can be planned, for example after fees rose, so a caller checks
   * this before treating an empty plan as a finished sweep.
   */
  suspend fun hasUnfinishedRounds(): Result<Boolean, Error>
}

sealed interface SweepRunOutcome {
  /**
   * No coin left can move in this run. [broadcastTxids] are the transactions this run broadcast.
   *
   * [coinsNotMoved] are the coins the server rejected this run, and the coins a node kept
   * refusing. Every other coin kept going. When it isn't empty the sweep isn't finished: nothing
   * about a rejection or refusal is saved, so the next run plans those coins again from the chain,
   * and the sweep prompt still finds them.
   */
  data class Complete(
    val broadcastTxids: Set<String>,
    val coinsNotMoved: List<SweepCoinNotMoved>,
  ) : SweepRunOutcome

  /**
   * The server's active keyset isn't the one this sweep pays, because another device finished a
   * recovery. The rounds that broadcast nothing were dropped, and the sweep stops. Saved rounds
   * that pay another keyset with a transaction left to send are all deleted.
   */
  data object DestinationChanged : SweepRunOutcome
}

/**
 * A coin that didn't move in a run, with the server's rejection [code], for example
 * `SANCTIONED_ADDRESS`, or `REFUSED_BY_NODE` when a node kept refusing its transaction.
 */
data class SweepCoinNotMoved(
  val outPoint: WalletUtxoOutPoint,
  val code: String,
)

/**
 * @property roundsBroadcast rounds of this sweep with at least one broadcast transaction.
 * @property coinsBroadcast coins of this sweep whose transaction was broadcast.
 * @property coinsWaitingToConfirm coins whose broadcast transaction hasn't confirmed yet. A sweep
 *   with any is still moving coins, even after the run completes.
 * @property coinsInRound coins in the round being signed now.
 */
data class SweepProgress(
  val roundsBroadcast: Int,
  val coinsBroadcast: Int,
  val coinsWaitingToConfirm: Int,
  val coinsInRound: Int,
)
