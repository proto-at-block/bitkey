package build.wallet.recovery.sweep.round

import build.wallet.db.DbError
import build.wallet.db.DbQueryError
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import kotlinx.datetime.Instant

/** A [SweepRoundDao] that can stop the app at a write, which then fails without saving. */
class KillableSweepRoundDaoFake(val fake: SweepRoundDaoFake) : SweepRoundDao by fake {
  var killNextSetBroadcast = false

  /**
   * Steps taken so far: every write, plus each [step] a test takes for a call outside the database.
   * The step numbered [killAtStep] fails without doing anything, as if the app stopped right there.
   */
  var steps = 0
  var killAtStep: Int? = null

  /** What the app was doing when it stopped at [killAtStep], or null if it hasn't. */
  var killedAt: String? = null

  /** Takes a step called [name]. Returns false when the app stops here instead. */
  fun step(name: String): Boolean {
    steps++
    if (steps != killAtStep) return true
    killedAt = name
    return false
  }

  fun resetSteps(killAt: Int? = null) {
    steps = 0
    killAtStep = killAt
    killedAt = null
  }

  private fun killed(): Result<Unit, DbError> = Err(DbQueryError(cause = null, message = "killed"))

  override suspend fun saveRound(round: SweepRound): Result<Unit, DbError> {
    if (!step("saveRound")) return killed()
    return fake.saveRound(round)
  }

  override suspend fun deleteRound(
    sweepId: SweepId,
    roundNumber: Int,
  ): Result<Unit, DbError> {
    if (!step("deleteRound")) return killed()
    return fake.deleteRound(sweepId, roundNumber)
  }

  override suspend fun deleteSweep(sweepId: SweepId): Result<Unit, DbError> {
    if (!step("deleteSweep")) return killed()
    return fake.deleteSweep(sweepId)
  }

  override suspend fun saveServerSignedPsbts(
    sweepId: SweepId,
    roundNumber: Int,
    psbts: Map<Int, String>,
  ): Result<Unit, DbError> {
    if (!step("saveServerSignedPsbts")) return killed()
    return fake.saveServerSignedPsbts(sweepId, roundNumber, psbts)
  }

  override suspend fun setBroadcast(
    sweepId: SweepId,
    roundNumber: Int,
    txIndex: Int,
    broadcastAt: Instant,
  ): Result<Unit, DbError> {
    if (killNextSetBroadcast) {
      killNextSetBroadcast = false
      return killed()
    }
    if (!step("setBroadcast")) return killed()
    return fake.setBroadcast(sweepId, roundNumber, txIndex, broadcastAt)
  }

  override suspend fun setSuperseded(
    sweepId: SweepId,
    roundNumber: Int,
    txIndex: Int,
    supersededAt: Instant,
  ): Result<Unit, DbError> {
    if (!step("setSuperseded")) return killed()
    return fake.setSuperseded(sweepId, roundNumber, txIndex, supersededAt)
  }
}
