package build.wallet.recovery.sweep

import build.wallet.account.AccountService
import build.wallet.account.AccountStatus.ActiveAccount
import build.wallet.activity.TransactionActivityOperations
import build.wallet.bitkey.account.FullAccount
import build.wallet.bitkey.keybox.Keybox
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logFailure
import build.wallet.recovery.sweep.SweepService.SweepError.NoFundsToSweep
import build.wallet.recovery.sweep.SweepService.SweepError.SweepGenerationFailed
import build.wallet.worker.RefreshOperationFilter
import build.wallet.worker.RunStrategy
import com.github.michaelbull.result.*
import com.github.michaelbull.result.coroutines.coroutineBinding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

@BitkeyInject(AppScope::class)
class SweepServiceImpl(
  private val accountService: AccountService,
  private val sweepGenerator: SweepGenerator,
  sweepSyncFrequency: SweepSyncFrequency,
) : SweepService, SweepSyncWorker {
  override val runStrategy: Set<RunStrategy> = setOf(
    RunStrategy.Startup(),
    RunStrategy.Refresh(
      type = RefreshOperationFilter.Subset(TransactionActivityOperations)
    ),
    RunStrategy.Periodic(
      interval = sweepSyncFrequency.value
    )
  )

  /**
   * Caches the value of the sweep required flag. Synced by the [executeWork].
   */
  override val sweepRequired = MutableStateFlow(false)

  override suspend fun checkForSweeps() {
    sweepRequired.value = isSweepRequired()
  }

  override fun markSweepHandled() {
    sweepRequired.value = false
  }

  override suspend fun executeWork() {
    sweepRequired.value = isSweepRequired()
  }

  /**
   * Returns `true` if customer should perform a sweep transaction.
   *
   * This runs at startup, on refresh and every few minutes, and only needs a yes or no. It
   * generates an estimate so it doesn't reveal, persist and register a destination address on every
   * check; an address is only revealed once the customer actually prepares the sweep. A private
   * destination without a descriptor backup now shows the prompt too, and preparing the sweep then
   * fails at the backup check.
   */
  private suspend fun isSweepRequired(): Boolean {
    val accountStatus = accountService.accountStatus().first().get()
    val activeFullAccount = (accountStatus as? ActiveAccount)?.account as? FullAccount

    return if (activeFullAccount != null) {
      sweepGenerator.generateSweep(
        keybox = activeFullAccount.keybox,
        sweepContext = SweepContext.InactiveWallet,
        context = SweepGenerationContext.Estimate()
      )
        .map { it.isNotEmpty() }
        .logFailure { "Failure Generating Sweep used to check for funds on old wallets" }
        .get() ?: false
    } else {
      false
    }
  }

  override suspend fun prepareSweep(
    keybox: Keybox,
    sweepContext: SweepContext,
  ): Result<Sweep?, Error> = prepareSweepInternal(keybox, sweepContext, SweepGenerationContext.Real)

  override suspend fun estimateSweepToActiveKeyset(
    keybox: Keybox,
    sweepContext: SweepContext,
  ): Result<Sweep, SweepService.SweepError> =
    estimatePreparedSweep(keybox, sweepContext, SweepGenerationContext.Estimate())

  override suspend fun estimateSweepWithMockDestination(
    keybox: Keybox,
    sweepContext: SweepContext,
  ): Result<Sweep, SweepService.SweepError> =
    estimatePreparedSweep(
      keybox,
      sweepContext,
      SweepGenerationContext.Estimate(includeActiveKeyset = true)
    )

  private suspend fun estimatePreparedSweep(
    keybox: Keybox,
    sweepContext: SweepContext,
    context: SweepGenerationContext.Estimate,
  ): Result<Sweep, SweepService.SweepError> =
    coroutineBinding {
      val sweep = prepareSweepInternal(keybox, sweepContext, context)
        .mapError { SweepGenerationFailed(it) }
        .bind()

      // If sweep is null, there are no funds to sweep (either zero balance or fees exceed balance).
      sweep ?: Err(NoFundsToSweep).bind()
    }

  private suspend fun prepareSweepInternal(
    keybox: Keybox,
    sweepContext: SweepContext,
    context: SweepGenerationContext,
  ): Result<Sweep?, Error> =
    coroutineBinding {
      val sweepPsbts = sweepGenerator.generateSweep(keybox, sweepContext, context).bind()

      when {
        sweepPsbts.isEmpty() -> null
        else -> Sweep(unsignedPsbts = sweepPsbts.toSet())
      }
    }
}
