package build.wallet.statemachine.data.recovery.sweep

import androidx.compose.runtime.*
import build.wallet.f8e.mobilepay.HardwareVerificationRequiredError
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.Companion.sweepPriority
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.device.wipe.DeviceWipeEligibilityService
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClient
import build.wallet.feature.FeatureFlagService
import build.wallet.feature.flags.SweepPerCoinFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.keybox.wallet.AppSpendingWalletProvider
import build.wallet.logging.logFailure
import build.wallet.recovery.sweep.Sweep
import build.wallet.recovery.sweep.SweepContext
import build.wallet.recovery.sweep.SweepPsbt
import build.wallet.recovery.sweep.SweepService
import build.wallet.recovery.sweep.SweepSignaturePlan
import build.wallet.recovery.sweep.round.SweepCoinNotMoved
import build.wallet.recovery.sweep.round.SweepRoundRunner
import build.wallet.recovery.sweep.round.SweepRunOutcome
import build.wallet.statemachine.data.recovery.sweep.SweepData.*
import build.wallet.statemachine.data.recovery.sweep.SweepDataStateMachineImpl.State.*
import build.wallet.time.MinimumLoadingDuration
import build.wallet.time.withMinimumDelay
import com.github.michaelbull.result.*
import com.github.michaelbull.result.coroutines.coroutineBinding
import kotlinx.coroutines.flow.first

@BitkeyInject(AppScope::class)
class SweepDataStateMachineImpl(
  private val sweepService: SweepService,
  private val mobilePaySigningF8eClient: MobilePaySigningF8eClient,
  private val appSpendingWalletProvider: AppSpendingWalletProvider,
  private val bitcoinWalletService: BitcoinWalletService,
  private val deviceWipeEligibilityService: DeviceWipeEligibilityService,
  private val minimumLoadingDuration: MinimumLoadingDuration,
  private val sweepRoundRunner: SweepRoundRunner,
  private val sweepPerCoinFeatureFlag: SweepPerCoinFeatureFlag,
  private val featureFlagService: FeatureFlagService,
) : SweepDataStateMachine {
  private sealed interface State {
    data object GeneratingPsbtsState : State

    /**
     * @property runsInSavedRounds the sweep runs in saved rounds, and [sweep] is only an estimate
     * for review. Its PSBTs are never signed.
     */
    data class PsbtsGeneratedState(
      val sweep: Sweep,
      val runsInSavedRounds: Boolean = false,
    ) : State

    /**
     * We didn't find any funds to move, or the amount of funds are lower than the network fees
     * required to move them.
     */
    data object NoFundsFoundState : State

    /**
     * Awaiting hardware to sign sweep PSBTs that require hardware signing to be broadcasted.
     */
    data class AwaitingHardwareSignedSweepsState(
      val sweep: Sweep,
    ) : State {
      init {
        val hasPsbtsRequiringHwSign = sweep.psbtsRequiringHwSign.isNotEmpty()
        require(hasPsbtsRequiringHwSign) {
          "needsHwSign must not be empty"
        }
      }
    }

    /**
     * Signing sweep psbts with app + f8e/hardware and broadcasting.
     */
    data class SignAndBroadcastState(
      val allPsbts: Set<SweepPsbt>,
      val sweep: Sweep,
      val runsInSavedRounds: Boolean = false,
    ) : State

    /**
     * Sweep signing is blocked until the user completes hardware verification out-of-band.
     *
     * @property afterDismissal where the sweep goes once the user dismisses verification. Saved
     * rounds prepare the sweep again, so their estimate is never signed.
     */
    data class HardwareVerificationRequiredState(
      val error: HardwareVerificationRequiredError,
      val afterDismissal: State,
    ) : State

    /**
     * Failed to generate sweep psbts.
     */
    data class GeneratePsbtsFailedState(
      val error: Error,
    ) : State

    /**
     * Successfully broadcast sweep psbts.
     */
    data class SweepSuccessState(
      val sweep: Sweep,
    ) : State

    data object SweepSuccessNoDataState : State

    /**
     * Nothing new can move, but saved rounds have transactions to finish, so the runner finishes
     * them before the sweep counts as done.
     */
    data object FinishingSavedRoundsState : State

    /**
     * Failed to sign or broadcast sweep psbts.
     */
    data class SweepFailedState(
      val cause: Throwable,
    ) : State
  }

  @Composable
  override fun model(props: SweepDataProps): SweepData {
    var sweepState: State by remember { mutableStateOf(GeneratingPsbtsState) }

    return when (val state = sweepState) {
      /** Initial state */
      GeneratingPsbtsState -> {
        LaunchedEffect("generate-psbts") {
          withMinimumDelay(minimumLoadingDuration.value) {
            prepareSweepForReview(props)
          }
            .onSuccess { prepared ->
              when (prepared) {
                PreparedSweep.FinishSavedRounds -> sweepState = FinishingSavedRoundsState
                // If SweepService determines we have no funds remaining to sweep,
                // either we have already successfully swept funds last session (in which case,
                // hasAttemptedSweep will be true), or our previous wallet had no funds to begin
                // with (hasAttemptedSweep == false).
                PreparedSweep.NothingToMove -> {
                  sweepService.markSweepHandled()
                  if (props.hasAttemptedSweep) {
                    sweepState = SweepSuccessNoDataState
                  } else {
                    // Private wallet migration skips the zero-balance screen, but W3 upgrade
                    // shows it as the final sweep step.
                    if (props.sweepContext is SweepContext.PrivateWalletMigration) {
                      props.onSuccess()
                    } else {
                      sweepState = NoFundsFoundState
                    }
                  }
                }
                is PreparedSweep.Review -> sweepState = PsbtsGeneratedState(prepared.sweep, prepared.runsInSavedRounds)
              }
            }
            .onFailure { err -> sweepState = GeneratePsbtsFailedState(err) }
        }
        GeneratingPsbtsData
      }

      /** Error state: PSBT generation failed */
      is GeneratePsbtsFailedState ->
        GeneratePsbtsFailedData(state.error) {
          sweepState = GeneratingPsbtsState
        }

      /** Transactions have been generated, waiting on user confirmation */
      is PsbtsGeneratedState ->
        PsbtsGeneratedData(
          totalFeeAmount = state.sweep.totalFeeAmount,
          totalTransferAmount = state.sweep.totalTransferAmount,
          destinationAddress = state.sweep.destinationAddress,
          startSweep = {
            sweepState =
              if (state.sweep.psbtsRequiringHwSign.isEmpty()) {
                // no psbts that need to be signed with hardware, all psbts are signable with app + f8e,
                // ready to broadcast after signing
                SignAndBroadcastState(state.sweep.unsignedPsbts, state.sweep, state.runsInSavedRounds)
              } else {
                AwaitingHardwareSignedSweepsState(sweep = state.sweep)
              }
          }
        )

      is AwaitingHardwareSignedSweepsState ->
        AwaitingHardwareSignedSweepsData(
          needsHwSign = state.sweep.psbtsRequiringHwSign,
          addHwSignedSweeps = { hwSignedPsbts ->
            val mergedPsbts = mergeHwSignedPsbts(state.sweep.unsignedPsbts, hwSignedPsbts)
            sweepState = SignAndBroadcastState(mergedPsbts, state.sweep)
          },
          cancelHwSign = {
            // Go back to PsbtsGeneratedState to allow the user to retry
            sweepState = PsbtsGeneratedState(state.sweep)
          }
        )

      /** Asynchronously signing transactions using app + server, and then broadcasting */
      is SignAndBroadcastState -> {
        LaunchedEffect("sign-and-broadcast") {
          props.onAttemptSweep()
          val broadcastTxids = signAndBroadcastPsbts(props, state)
            .fold(
              success = { it },
              failure = {
                sweepState = when (it) {
                  is HardwareVerificationRequiredError -> HardwareVerificationRequiredState(
                    error = it,
                    afterDismissal = if (state.runsInSavedRounds) {
                      GeneratingPsbtsState
                    } else {
                      PsbtsGeneratedState(state.sweep)
                    }
                  )
                  else -> SweepFailedState(it)
                }
                return@LaunchedEffect
              }
            )

          recordActualW3UpgradeSweepTxidsIfNeeded(props, broadcastTxids)
            .onFailure {
              sweepState = SweepFailedState(it)
              return@LaunchedEffect
            }

          sweepService.markSweepHandled()
          sweepState = SweepSuccessState(state.sweep)
        }
        SigningAndBroadcastingSweepsData
      }

      is NoFundsFoundState ->
        NoFundsFoundData(
          proceed = props.onSuccess
        )

      is HardwareVerificationRequiredState ->
        HardwareVerificationRequiredData(
          privilegedActionInstance = state.error.privilegedActionInstance,
          dismiss = { sweepState = state.afterDismissal }
        )

      /** Terminal state: Sweep succeeded */
      is SweepSuccessState ->
        SweepCompleteData(
          totalFeeAmount = state.sweep.totalFeeAmount,
          totalTransferAmount = state.sweep.totalTransferAmount,
          destinationAddress = state.sweep.destinationAddress,
          proceed = props.onSuccess
        )

      is SweepSuccessNoDataState ->
        SweepCompleteNoData(props.onSuccess)

      is FinishingSavedRoundsState -> {
        LaunchedEffect("finish-saved-rounds") {
          props.onAttemptSweep()
          runSavedRounds(props)
            .onSuccess {
              sweepService.markSweepHandled()
              sweepState = SweepSuccessNoDataState
            }
            .onFailure {
              sweepState = when (it) {
                is HardwareVerificationRequiredError -> HardwareVerificationRequiredState(
                  error = it,
                  afterDismissal = GeneratingPsbtsState
                )
                else -> SweepFailedState(it)
              }
            }
        }
        SigningAndBroadcastingSweepsData
      }

      /** Terminal state: Sweep failed */
      is SweepFailedState ->
        SweepFailedData(
          cause = state.cause,
          retry = {
            sweepState = GeneratingPsbtsState
          }
        )
    }
  }

  private suspend fun recordActualW3UpgradeSweepTxidsIfNeeded(
    props: SweepDataProps,
    broadcastTxids: Set<String>,
  ): Result<Unit, Error> {
    if (props.sweepContext !is SweepContext.W3Upgrade) {
      return Ok(Unit)
    }

    return deviceWipeEligibilityService.recordW3UpgradeSweepTxids(broadcastTxids)
      .logFailure { "Failed to record W3 upgrade broadcast txids" }
  }

  private fun mergeHwSignedPsbts(
    allPsbts: Set<SweepPsbt>,
    hwSignedPsbts: Set<Psbt>,
  ): Set<SweepPsbt> {
    val indexedHwSignedPsbts: Map<String, Psbt> = hwSignedPsbts.associateBy { it.id }
    return allPsbts
      .map { sweep ->
        indexedHwSignedPsbts[sweep.psbt.id]
          ?.let { sweep.copy(psbt = it) } ?: sweep
      }
      .toSet()
  }

  private suspend fun signAndBroadcastPsbts(
    props: SweepDataProps,
    state: SignAndBroadcastState,
  ): Result<Set<String>, Throwable> {
    if (state.runsInSavedRounds) {
      return runSavedRounds(props)
    }
    return Ok(state.allPsbts)
      .mapAll { signAndBroadcastPsbt(props, it) }
      .map { it.toSet() }
  }

  /**
   * Prepares the sweep for review.
   *
   * A recovery that keeps coins separate, and that the app and server sign on their own, runs in
   * saved rounds. The runner plans again from the chain and gives each coin its address, so review
   * only needs an estimate, which doesn't reveal or register addresses. Revealing them here would
   * push the addresses the rounds use further along the wallet, every time the sweep is prepared.
   * When the estimate finds nothing to move, saved rounds can still have transactions to finish.
   * Anything that needs the hardware is prepared and signed the way it is today.
   *
   * The flag is read once flags are initialized, as the generator reads it. Read too early, at
   * launch, it could be off here and on in the generator, and saved rounds would be signed today's
   * way.
   */
  private suspend fun prepareSweepForReview(props: SweepDataProps): Result<PreparedSweep, Error> =
    coroutineBinding {
      if (props.sweepContext is SweepContext.Recovery && keepsCoinsSeparate()) {
        val estimate = sweepService.estimateSweepToActiveKeyset(props.keybox, props.sweepContext)
        if (estimate.isOk) {
          val sweep = estimate.value
          if (sweep.unsignedPsbts.all { it.signaturePlan == SweepSignaturePlan.AppAndServer }) {
            return@coroutineBinding PreparedSweep.Review(sweep, runsInSavedRounds = true)
          }
        } else {
          when (val error = estimate.error) {
            SweepService.SweepError.NoFundsToSweep ->
              return@coroutineBinding if (sweepRoundRunner.hasUnfinishedRounds().bind()) {
                PreparedSweep.FinishSavedRounds
              } else {
                PreparedSweep.NothingToMove
              }
            is SweepService.SweepError.SweepGenerationFailed -> Err(error.cause).bind()
          }
        }
      }
      val sweep = sweepService.prepareSweep(props.keybox, props.sweepContext).bind()
      if (sweep == null) PreparedSweep.NothingToMove else PreparedSweep.Review(sweep, runsInSavedRounds = false)
    }

  private suspend fun keepsCoinsSeparate(): Boolean {
    featureFlagService.flagsInitialized.first { it }
    return sweepPerCoinFeatureFlag.isEnabled()
  }

  private sealed interface PreparedSweep {
    data object NothingToMove : PreparedSweep

    data object FinishSavedRounds : PreparedSweep

    /**
     * @property runsInSavedRounds [sweep] is only an estimate, and the runner moves the coins.
     */
    data class Review(
      val sweep: Sweep,
      val runsInSavedRounds: Boolean,
    ) : PreparedSweep
  }

  /**
   * Runs the sweep in rounds, planned again from the chain, so the PSBTs on the review screen are
   * only its estimate. Today's screens show the outcome until the round screens land.
   */
  private suspend fun runSavedRounds(props: SweepDataProps): Result<Set<String>, Throwable> =
    sweepRoundRunner.runSweep(props.keybox, props.sweepContext)
      .flatMap { outcome ->
        when (outcome) {
          is SweepRunOutcome.Complete -> when {
            // Coins are still on the old keys, so this can't show success. Retry starts a new run.
            outcome.coinsNotMoved.isNotEmpty() -> Err(SweepCoinsNotMovedError(outcome.coinsNotMoved))
            else -> Ok(outcome.broadcastTxids)
          }
          SweepRunOutcome.DestinationChanged -> Err(SweepDestinationChangedError())
        }
      }

  private suspend fun signAndBroadcastPsbt(
    props: SweepDataProps,
    sweepPsbt: SweepPsbt,
  ): Result<String, Throwable> =
    coroutineBinding {
      // Apply app signature if required
      val appSignedPsbt = if (sweepPsbt.signaturePlan.requiresAppSignature) {
        val wallet = appSpendingWalletProvider.getSpendingWallet(sweepPsbt.sourceKeyset)
          .logFailure { "Failed to get spending wallet for source keyset ${sweepPsbt.sourceKeyset.localId}" }
          .bind()

        wallet.signPsbt(sweepPsbt.psbt)
          .logFailure { "Failed to add app signature to PSBT" }
          .bind()
      } else {
        sweepPsbt.psbt
      }

      // Apply server signature if required
      val fullySignedPsbt = if (sweepPsbt.signaturePlan.requiresServerSignature) {
        mobilePaySigningF8eClient.signWithSpecificKeyset(
          f8eEnvironment = props.keybox.config.f8eEnvironment,
          fullAccountId = props.keybox.fullAccountId,
          keysetId = sweepPsbt.sourceKeyset.f8eSpendingKeyset.keysetId,
          psbt = appSignedPsbt
        )
          .logFailure { "Failed to get server signature" }
          .bind()
      } else {
        appSignedPsbt
      }

      // Broadcast the fully signed PSBT
      val broadcastDetail = bitcoinWalletService
        .broadcast(
          psbt = fullySignedPsbt,
          estimatedTransactionPriority = sweepPriority()
        )
        .logFailure { "Error broadcasting sweep transaction." }
        .bind()

      broadcastDetail.transactionId
    }
}

/**
 * Another device finished a recovery while this one was moving coins, so the server's active
 * keyset isn't the one this sweep pays. The coins that haven't moved stay where they are, and that
 * recovery's sweep moves them.
 */
internal class SweepDestinationChangedError : Error("The active keyset changed during the sweep")

/**
 * The run finished, but some coins were rejected, so they're still on the old keys. Today's failure
 * screen shows this, with retry, until the round screens list [coinsNotMoved].
 */
internal class SweepCoinsNotMovedError(
  val coinsNotMoved: List<SweepCoinNotMoved>,
) : Error("The sweep finished with ${coinsNotMoved.size} coins not moved")
