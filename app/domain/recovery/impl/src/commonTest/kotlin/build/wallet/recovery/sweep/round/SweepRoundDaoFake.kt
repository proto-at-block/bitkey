package build.wallet.recovery.sweep.round

import build.wallet.catchingResult
import build.wallet.db.DbError
import build.wallet.db.DbQueryError
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.mapError
import kotlinx.datetime.Instant

class SweepRoundDaoFake : SweepRoundDao {
  private val rounds = mutableMapOf<SweepId, MutableMap<Int, SweepRound>>()

  override suspend fun saveRound(round: SweepRound): Result<Unit, DbError> {
    val sweepRounds = rounds.getOrPut(round.sweepId) { mutableMapOf() }
    if (round.roundNumber in sweepRounds) {
      return Err(DbQueryError(IllegalStateException("Round ${round.roundNumber} is already saved.")))
    }
    sweepRounds[round.roundNumber] = round
    return Ok(Unit)
  }

  override suspend fun getRounds(sweepId: SweepId): Result<List<SweepRound>, DbError> =
    Ok(rounds[sweepId].orEmpty().values.sortedBy { it.roundNumber })

  override suspend fun getLatestRound(sweepId: SweepId): Result<SweepRound?, DbError> =
    Ok(rounds[sweepId].orEmpty().values.maxByOrNull { it.roundNumber })

  override suspend fun deleteRound(
    sweepId: SweepId,
    roundNumber: Int,
  ): Result<Unit, DbError> {
    rounds[sweepId]?.remove(roundNumber)
    return Ok(Unit)
  }

  override suspend fun deleteSweep(sweepId: SweepId): Result<Unit, DbError> {
    rounds.remove(sweepId)
    return Ok(Unit)
  }

  override suspend fun setW3Progress(
    sweepId: SweepId,
    roundNumber: Int,
    uploadStarted: Boolean,
    chunksAcknowledged: Int,
    approvalRequested: Boolean,
  ): Result<Unit, DbError> =
    updateRound(sweepId, roundNumber) { round ->
      round.copy(
        w3Round = round.w3Round?.copy(
          uploadStarted = uploadStarted,
          chunksAcknowledged = chunksAcknowledged,
          approvalRequested = approvalRequested
        )
      )
    }

  override suspend fun saveHardwareSignatures(
    sweepId: SweepId,
    roundNumber: Int,
    signatures: Map<Int, SweepHardwareSignature>,
  ): Result<Unit, DbError> =
    updateTransactions(sweepId, roundNumber) { tx ->
      signatures[tx.txIndex]?.let { tx.copy(hardwareSignature = it) } ?: tx
    }

  override suspend fun saveServerSignedPsbts(
    sweepId: SweepId,
    roundNumber: Int,
    psbts: Map<Int, String>,
  ): Result<Unit, DbError> =
    updateTransactions(sweepId, roundNumber) { tx ->
      psbts[tx.txIndex]?.let { tx.copy(serverSignedPsbt = it) } ?: tx
    }

  override suspend fun setBroadcast(
    sweepId: SweepId,
    roundNumber: Int,
    txIndex: Int,
    broadcastAt: Instant,
  ): Result<Unit, DbError> =
    updateTransactions(sweepId, roundNumber) { tx ->
      if (tx.txIndex == txIndex) tx.copy(broadcastAt = broadcastAt) else tx
    }

  override suspend fun setSuperseded(
    sweepId: SweepId,
    roundNumber: Int,
    txIndex: Int,
    supersededAt: Instant,
  ): Result<Unit, DbError> =
    updateTransactions(sweepId, roundNumber) { tx ->
      if (tx.txIndex == txIndex) tx.copy(supersededAt = supersededAt) else tx
    }

  fun reset() {
    rounds.clear()
  }

  private fun updateTransactions(
    sweepId: SweepId,
    roundNumber: Int,
    update: (SweepRoundTransaction) -> SweepRoundTransaction,
  ): Result<Unit, DbError> =
    updateRound(sweepId, roundNumber) { round ->
      round.copy(transactions = round.transactions.map(update))
    }

  private fun updateRound(
    sweepId: SweepId,
    roundNumber: Int,
    update: (SweepRound) -> SweepRound,
  ): Result<Unit, DbError> {
    val sweepRounds = rounds[sweepId] ?: return Ok(Unit)
    val round = sweepRounds[roundNumber] ?: return Ok(Unit)
    // Like the real DAO, an update the round rejects fails without changing it.
    return catchingResult { sweepRounds[roundNumber] = update(round) }
      .mapError { DbQueryError(it) }
  }
}
