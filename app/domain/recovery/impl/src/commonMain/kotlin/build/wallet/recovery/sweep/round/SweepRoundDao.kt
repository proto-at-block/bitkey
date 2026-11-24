package build.wallet.recovery.sweep.round

import build.wallet.db.DbError
import com.github.michaelbull.result.Result
import kotlinx.datetime.Instant

/**
 * Saves [SweepRound]s on the device.
 *
 * Each write is one transaction, so a round's progress is either saved whole or not at all.
 * Callers save each step's result before they start the next one.
 */
interface SweepRoundDao {
  /**
   * Saves a new [round]. Fails when the sweep already has a round with that number: later
   * progress goes through the setters below, so a stale copy can't overwrite signatures they
   * saved. To build a round again, [deleteRound] it first.
   */
  suspend fun saveRound(round: SweepRound): Result<Unit, DbError>

  /** The sweep's rounds, oldest first. */
  suspend fun getRounds(sweepId: SweepId): Result<List<SweepRound>, DbError>

  /** The sweep's latest round, or null when it has none. */
  suspend fun getLatestRound(sweepId: SweepId): Result<SweepRound?, DbError>

  /**
   * Deletes one round, with its transactions and signatures, for example a round that broadcast
   * nothing when the destination keyset changed.
   */
  suspend fun deleteRound(
    sweepId: SweepId,
    roundNumber: Int,
  ): Result<Unit, DbError>

  /** Deletes every round of the sweep, once [canDeleteSweepRounds] says it can go. */
  suspend fun deleteSweep(sweepId: SweepId): Result<Unit, DbError>

  /** Saves the W3 upload progress of a round. */
  suspend fun setW3Progress(
    sweepId: SweepId,
    roundNumber: Int,
    uploadStarted: Boolean,
    chunksAcknowledged: Int,
    approvalRequested: Boolean,
  ): Result<Unit, DbError>

  /**
   * Saves hardware signatures by transaction index, for example one page. The caller has checked
   * each one against its PSBT.
   */
  suspend fun saveHardwareSignatures(
    sweepId: SweepId,
    roundNumber: Int,
    signatures: Map<Int, SweepHardwareSignature>,
  ): Result<Unit, DbError>

  /** Saves server-signed PSBTs by transaction index, for example one page. */
  suspend fun saveServerSignedPsbts(
    sweepId: SweepId,
    roundNumber: Int,
    psbts: Map<Int, String>,
  ): Result<Unit, DbError>

  /** Records that the transaction at [txIndex] was broadcast at [broadcastAt]. */
  suspend fun setBroadcast(
    sweepId: SweepId,
    roundNumber: Int,
    txIndex: Int,
    broadcastAt: Instant,
  ): Result<Unit, DbError>

  /**
   * Records that the transaction at [txIndex] was superseded at [supersededAt] by a replacement
   * that spends the same coin, so it's never broadcast again.
   */
  suspend fun setSuperseded(
    sweepId: SweepId,
    roundNumber: Int,
    txIndex: Int,
    supersededAt: Instant,
  ): Result<Unit, DbError>

}
