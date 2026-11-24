package build.wallet.recovery.sweep.round

import build.wallet.bitkey.keybox.Keybox
import build.wallet.recovery.sweep.SweepContext
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.MutableStateFlow

class SweepRoundRunnerFake : SweepRoundRunner {
  var runResult: Result<SweepRunOutcome, Error> = Ok(
    SweepRunOutcome.Complete(broadcastTxids = emptySet(), coinsNotMoved = emptyList())
  )

  var hasUnfinishedRoundsResult: Result<Boolean, Error> = Ok(false)

  /** The contexts of each run, in order. */
  val runs = mutableListOf<SweepContext>()

  override val progress = MutableStateFlow<SweepProgress?>(null)

  override suspend fun runSweep(
    keybox: Keybox,
    sweepContext: SweepContext,
  ): Result<SweepRunOutcome, Error> {
    runs += sweepContext
    return runResult
  }

  override suspend fun hasUnfinishedRounds(): Result<Boolean, Error> = hasUnfinishedRoundsResult

  fun reset() {
    runResult = Ok(SweepRunOutcome.Complete(broadcastTxids = emptySet(), coinsNotMoved = emptyList()))
    hasUnfinishedRoundsResult = Ok(false)
    runs.clear()
    progress.value = null
  }
}
