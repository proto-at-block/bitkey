package build.wallet.statemachine.data.sweep

import bitkey.privilegedactions.AuthorizationStrategy
import bitkey.privilegedactions.AuthorizationStrategyType
import bitkey.privilegedactions.PrivilegedActionInstance
import bitkey.privilegedactions.PrivilegedActionType
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkError.Generic
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.wallet.SpendingWallet
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitcoin.wallet.isAppSignedWithKeyset
import build.wallet.bitkey.factor.PhysicalFactor
import build.wallet.bitkey.keybox.KeyboxMock
import build.wallet.bitkey.keybox.SoftwareKeybox
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.bitkey.spending.SpendingKeysetMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.device.wipe.DeviceWipeEligibilityServiceFake
import build.wallet.f8e.mobilepay.HardwareVerificationRequiredError
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClientMock
import build.wallet.f8e.mobilepay.isServerSignedWithKeyset
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagServiceFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.flags.SweepPerCoinFeatureFlag
import build.wallet.keybox.wallet.AppSpendingWalletProvider
import build.wallet.ktor.result.HttpError.NetworkError
import build.wallet.ktor.result.NetworkingError
import build.wallet.recovery.sweep.*
import build.wallet.recovery.sweep.round.SweepCoinNotMoved
import build.wallet.recovery.sweep.round.SweepRoundRunnerFake
import build.wallet.recovery.sweep.round.SweepRunOutcome
import build.wallet.statemachine.core.test
import build.wallet.statemachine.core.testWithVirtualTime
import build.wallet.statemachine.data.recovery.sweep.SweepData.*
import build.wallet.statemachine.data.recovery.sweep.SweepDataProps
import build.wallet.statemachine.data.recovery.sweep.SweepDataStateMachineImpl
import build.wallet.statemachine.data.recovery.sweep.SweepCoinsNotMovedError
import build.wallet.statemachine.data.recovery.sweep.SweepDestinationChangedError
import build.wallet.time.MinimumLoadingDuration
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeTypeOf
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import kotlinx.coroutines.CompletableDeferred
import kotlin.time.Duration

// Large end-to-end coverage for sweep flows; splitting would hurt cohesion.
@Suppress("LargeClass")
class SweepDataStateMachineImplTests : FunSpec({
  val sweepService = SweepServiceMock()
  val serverSigner = MobilePaySigningF8eClientMock(turbines::create)
  val spendingWallets = mutableMapOf<String, SpendingWalletMock>()
  val appSpendingWalletProvider =
    object : AppSpendingWalletProvider {
      override suspend fun getSpendingWallet(
        keyset: SpendingKeyset,
      ): Result<SpendingWallet, Throwable> {
        val wallet =
          spendingWallets.getOrPut(keyset.localId) {
            SpendingWalletMock(turbines::create, keyset.localId)
          }
        return Ok(wallet)
      }

      override suspend fun getSpendingWallet(
        keybox: SoftwareKeybox,
      ): Result<SpendingWallet, Throwable> {
        TODO("Software wallet does not support sweeps yet")
      }
  }
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val deviceWipeEligibilityService = DeviceWipeEligibilityServiceFake()
  val sweepRoundRunner = SweepRoundRunnerFake()
  val sweepPerCoinFlag = SweepPerCoinFeatureFlag(FeatureFlagDaoFake())
  val featureFlagService = FeatureFlagServiceFake()
  val stateMachine =
    SweepDataStateMachineImpl(
      sweepService,
      serverSigner,
      appSpendingWalletProvider,
      bitcoinWalletService,
      deviceWipeEligibilityService,
      MinimumLoadingDuration(Duration.ZERO),
      sweepRoundRunner,
      sweepPerCoinFlag,
      featureFlagService
    )

  beforeTest {
    // Remove the previous test's spending wallet turbines.
    // We reuse the same keyset mocks for each test. The id of those keysets are used as
    // turbine names. We need to clear the turbines to avoid turbine name collisions between
    // tests - turbine names must be unique. This runs in beforeTest because a spec's afterTest
    // runs before the turbine extension's, which would drop the turbines before their unconsumed
    // events are checked.
    spendingWallets.values.forEach { wallet ->
      turbines.removeTurbine { name -> name.startsWith(wallet.identifier) }
    }
    spendingWallets.clear()
    featureFlagService.flagsInitialized.value = true
  }

  afterTest {
    sweepService.reset()
    serverSigner.reset()
    bitcoinWalletService.reset()
    deviceWipeEligibilityService.reset()
    sweepRoundRunner.reset()
    sweepPerCoinFlag.reset()
    featureFlagService.reset()
  }

  fun props(onAttemptSweep: () -> Unit = {}) =
    SweepDataProps(
      hasAttemptedSweep = false,
      onAttemptSweep = onAttemptSweep,
      keybox = KeyboxMock,
      sweepContext = SweepContext.InactiveWallet,
      onSuccess = {}
    )

  context("recovery that keeps coins separate") {
    val recovery = SweepContext.Recovery(PhysicalFactor.Hardware)
    val appAndServerPsbts = setOf(
      SweepPsbt(PsbtMock.copyId("coin-1"), SweepSignaturePlan.AppAndServer, SpendingKeysetMock, "bc1qone"),
      SweepPsbt(PsbtMock.copyId("coin-2"), SweepSignaturePlan.AppAndServer, SpendingKeysetMock, "bc1qtwo")
    )

    val hardwareVerificationRequired = HardwareVerificationRequiredError(
      PrivilegedActionInstance(
        id = "verify-hardware-serial",
        privilegedActionType = PrivilegedActionType.VERIFY_HARDWARE_SERIAL,
        authorizationStrategy = AuthorizationStrategy.OutOfBand(
          authorizationStrategyType = AuthorizationStrategyType.OUT_OF_BAND
        )
      )
    )
    val completeRun = Ok(SweepRunOutcome.Complete(broadcastTxids = setOf("tx-1"), coinsNotMoved = emptyList()))

    fun recoveryProps(sweepContext: SweepContext = recovery) = props().copy(sweepContext = sweepContext)

    suspend fun expectTodaysSigning(
      props: SweepDataProps,
      psbts: Set<SweepPsbt>,
    ) {
      stateMachine.test(props) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepCompleteData>()
      }
      val wallet = spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
      repeat(psbts.size) {
        wallet.signPsbtCalls.awaitItem()
        serverSigner.signWithSpecificKeysetCalls.awaitItem()
      }
      bitcoinWalletService.broadcastedPsbts.value.map { it.id }
        .shouldContainExactlyInAnyOrder(psbts.map { it.psbt.id })
      sweepRoundRunner.runs.shouldBeEmpty()
      sweepService.estimateSweepToActiveKeysetCalls.shouldBeEmpty()
      sweepService.prepareSweepCalls.shouldContainExactly(props.sweepContext)
    }

    beforeTest {
      sweepPerCoinFlag.setFlagValue(BooleanFlag(true))
      sweepService.estimateSweepToActiveKeysetResult = Ok(Sweep(unsignedPsbts = appAndServerPsbts))
      sweepService.prepareSweepResult = Ok(Sweep(unsignedPsbts = appAndServerPsbts))
    }

    test("runs in saved rounds instead of signing the reviewed PSBTs, and completes") {
      var attempted = false
      sweepService.sweepRequired.value = true
      sweepRoundRunner.runResult = Ok(
        SweepRunOutcome.Complete(broadcastTxids = setOf("tx-1", "tx-2"), coinsNotMoved = emptyList())
      )

      stateMachine.test(props(onAttemptSweep = { attempted = true }).copy(sweepContext = recovery)) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepCompleteData>()
      }

      attempted.shouldBeTrue()
      // Review uses an estimate, so preparing the sweep doesn't reveal an address per coin.
      sweepService.estimateSweepToActiveKeysetCalls.shouldContainExactly(recovery)
      sweepService.prepareSweepCalls.shouldBeEmpty()
      sweepRoundRunner.runs.shouldContainExactly(recovery)
      bitcoinWalletService.broadcastedPsbts.value.shouldBeEmpty()
      sweepService.sweepRequired.value.shouldBe(false)
    }

    test("a run that leaves coins not moved doesn't show success, and retry prepares the sweep again") {
      val notMoved = SweepCoinNotMoved(WalletUtxoOutPoint(BitcoinTransactionId("coin-2"), 0u), "SANCTIONED_ADDRESS")
      sweepService.sweepRequired.value = true
      sweepRoundRunner.runResult = Ok(
        SweepRunOutcome.Complete(
          broadcastTxids = setOf("tx-1"),
          coinsNotMoved = listOf(notMoved)
        )
      )

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        val failed = awaitItem().shouldBeTypeOf<SweepFailedData>()
        failed.cause.shouldBeTypeOf<SweepCoinsNotMovedError>().coinsNotMoved.shouldContainExactly(notMoved)
        failed.retry()
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      }

      sweepService.sweepRequired.value.shouldBe(true)
      sweepService.estimateSweepToActiveKeysetCalls.shouldContainExactly(recovery, recovery)
      sweepService.prepareSweepCalls.shouldBeEmpty()
    }

    test("an estimate with nothing to move shows no funds found") {
      sweepService.estimateSweepToActiveKeysetResult = Err(SweepService.SweepError.NoFundsToSweep)

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<NoFundsFoundData>()
      }
      sweepService.prepareSweepCalls.shouldBeEmpty()
    }

    test("with nothing new to move, saved rounds with transactions to finish are run before the sweep is done") {
      sweepService.sweepRequired.value = true
      sweepService.estimateSweepToActiveKeysetResult = Err(SweepService.SweepError.NoFundsToSweep)
      sweepRoundRunner.hasUnfinishedRoundsResult = Ok(true)

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepCompleteNoData>()
      }
      sweepRoundRunner.runs.shouldContainExactly(recovery)
      sweepService.prepareSweepCalls.shouldBeEmpty()
      sweepService.sweepRequired.value.shouldBe(false)
    }

    test("saved rounds that still can't finish show the failure, and retry checks them again") {
      sweepService.sweepRequired.value = true
      sweepService.estimateSweepToActiveKeysetResult = Err(SweepService.SweepError.NoFundsToSweep)
      sweepRoundRunner.hasUnfinishedRoundsResult = Ok(true)
      sweepRoundRunner.runResult = Err(Error("The server didn't sign 1 sweep transactions"))

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepFailedData>().retry()
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepFailedData>()
      }
      sweepRoundRunner.runs.shouldContainExactly(recovery, recovery)
      sweepService.sweepRequired.value.shouldBe(true)
    }

    test("at launch, the flag is read once flags are initialized, so saved rounds aren't signed today's way") {
      featureFlagService.flagsInitialized.value = false
      sweepPerCoinFlag.setFlagValue(BooleanFlag(false))

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        // Initialization finishes while preparation waits, and turns the flag on.
        sweepPerCoinFlag.setFlagValue(BooleanFlag(true))
        featureFlagService.flagsInitialized.value = true
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepCompleteData>()
      }
      sweepService.prepareSweepCalls.shouldBeEmpty()
      sweepRoundRunner.runs.shouldContainExactly(recovery)
      bitcoinWalletService.broadcastedPsbts.value.shouldBeEmpty()
    }

    test("an estimate that fails shows the generation failure") {
      sweepService.estimateSweepToActiveKeysetResult =
        Err(SweepService.SweepError.SweepGenerationFailed(Error("couldn't plan")))

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<GeneratePsbtsFailedData>()
      }
      sweepService.prepareSweepCalls.shouldBeEmpty()
    }

    test("another device's recovery changing the active keyset fails the sweep") {
      sweepRoundRunner.runResult = Ok(SweepRunOutcome.DestinationChanged)

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepFailedData>().cause.shouldBeTypeOf<SweepDestinationChangedError>()
      }
    }

    test("a failed run shows the failure, and retry prepares the sweep again") {
      sweepRoundRunner.runResult = Err(Error("server didn't process every transaction"))

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepFailedData>().retry()
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      }
    }

    test("after hardware verification during a run, the sweep is prepared again, so the estimate is never signed") {
      sweepRoundRunner.runResult = Err(hardwareVerificationRequired)

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        val verification = awaitItem().shouldBeTypeOf<HardwareVerificationRequiredData>()
        verification.privilegedActionInstance.shouldBe(hardwareVerificationRequired.privilegedActionInstance)
        sweepRoundRunner.runResult = completeRun
        verification.dismiss()
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepCompleteData>()
      }
      sweepRoundRunner.runs.shouldContainExactly(recovery, recovery)
      sweepService.estimateSweepToActiveKeysetCalls.shouldContainExactly(recovery, recovery)
      sweepService.prepareSweepCalls.shouldBeEmpty()
      bitcoinWalletService.broadcastedPsbts.value.shouldBeEmpty()
    }

    test("finishing saved rounds shows hardware verification, and after it the rounds are checked again") {
      sweepService.sweepRequired.value = true
      sweepService.estimateSweepToActiveKeysetResult = Err(SweepService.SweepError.NoFundsToSweep)
      sweepRoundRunner.hasUnfinishedRoundsResult = Ok(true)
      sweepRoundRunner.runResult = Err(hardwareVerificationRequired)

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        val verification = awaitItem().shouldBeTypeOf<HardwareVerificationRequiredData>()
        verification.privilegedActionInstance.shouldBe(hardwareVerificationRequired.privilegedActionInstance)
        sweepRoundRunner.runResult = completeRun
        verification.dismiss()
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
        awaitItem().shouldBeTypeOf<SweepCompleteNoData>()
      }
      sweepRoundRunner.runs.shouldContainExactly(recovery, recovery)
      sweepService.sweepRequired.value.shouldBe(false)
    }

    test("with the flag off, a recovery signs each reviewed PSBT as it does today") {
      sweepPerCoinFlag.setFlagValue(BooleanFlag(false))

      expectTodaysSigning(recoveryProps(), appAndServerPsbts)
    }

    test("a sweep that isn't a recovery signs each reviewed PSBT as it does today") {
      expectTodaysSigning(recoveryProps(SweepContext.InactiveWallet), appAndServerPsbts)
    }

    test("a recovery with a PSBT the hardware signs is prepared and signed as it is today") {
      val hardwarePsbt = PsbtMock.copyId("needs-hw")
      val withHardware = Sweep(
        unsignedPsbts = appAndServerPsbts +
          SweepPsbt(hardwarePsbt, SweepSignaturePlan.HardwareAndServer, PrivateSpendingKeysetMock, "bc1qhw")
      )
      sweepService.estimateSweepToActiveKeysetResult = Ok(withHardware)
      sweepService.prepareSweepResult = Ok(withHardware)

      stateMachine.test(recoveryProps()) {
        awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
        awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
        awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
      }
      // The estimate is only used to decide; what's signed comes from a real preparation.
      sweepService.prepareSweepCalls.shouldContainExactly(recovery)
      sweepRoundRunner.runs.shouldBeEmpty()
    }
  }

  test("failed to generate sweep") {
    sweepService.prepareSweepResult = Err(Error())

    stateMachine.test(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<GeneratePsbtsFailedData>()
    }
  }

  test("no funds found") {
    sweepService.prepareSweepResult = Ok(null)

    stateMachine.test(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()

      awaitItem().shouldBeTypeOf<NoFundsFoundData>()
    }
  }

  test("sign and broadcast - need only app + server to sign") {
    val expectedSweepPsbts =
      listOf(
        SweepPsbt(
          PsbtMock.copyId("app-1"),
          SweepSignaturePlan.AppAndServer,
          SpendingKeysetMock,
          "bc1qtest"
        ),
        SweepPsbt(
          PsbtMock.copyId("app-2"),
          SweepSignaturePlan.AppAndServer,
          PrivateSpendingKeysetMock,
          "bc1qtest"
        )
      )
    val totalFeeAmount = PsbtMock.fee.amount + PsbtMock.fee.amount
    val totalTransferAmount = PsbtMock.amountBtc + PsbtMock.amountBtc
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    stateMachine.test(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()

      val psbtsGenerated = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      psbtsGenerated.totalFeeAmount.shouldBe(totalFeeAmount)
      psbtsGenerated.totalTransferAmount.shouldBe(totalTransferAmount)
      psbtsGenerated.destinationAddress.shouldBe("bc1qtest")

      /** User confirms sweep */
      psbtsGenerated.startSweep()

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
      val sweepComplete = awaitItem().shouldBeTypeOf<SweepCompleteData>()
      sweepComplete.totalFeeAmount.shouldBe(totalFeeAmount)
      sweepComplete.totalTransferAmount.shouldBe(totalTransferAmount)
      sweepComplete.destinationAddress.shouldBe("bc1qtest")

      val walletForKeyset1 = spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
      walletForKeyset1.signPsbtCalls.awaitItem()
        .shouldBeTypeOf<Psbt>()
        .id.shouldBe(expectedSweepPsbts[0].psbt.id)

      val walletForKeyset2 = spendingWallets[PrivateSpendingKeysetMock.localId].shouldNotBeNull()
      walletForKeyset2.signPsbtCalls.awaitItem()
        .shouldBeTypeOf<Psbt>()
        .id.shouldBe(expectedSweepPsbts[1].psbt.id)

      serverSigner.signWithSpecificKeysetCalls.awaitItem()
      serverSigner.signWithSpecificKeysetCalls.awaitItem()

      val psbt1 = bitcoinWalletService.broadcastedPsbts.value.single {
        it.id == expectedSweepPsbts[0].psbt.id
      }
      psbt1.isServerSignedWithKeyset(expectedSweepPsbts[0].sourceKeyset.f8eSpendingKeyset.keysetId)
        .shouldBeTrue()
      psbt1.isAppSignedWithKeyset(expectedSweepPsbts[0].sourceKeyset).shouldBeTrue()

      val psbt2 = bitcoinWalletService.broadcastedPsbts.value.single {
        it.id == expectedSweepPsbts[1].psbt.id
      }
      psbt2.id.shouldBe(expectedSweepPsbts[1].psbt.id)
      psbt2.isServerSignedWithKeyset(expectedSweepPsbts[1].sourceKeyset.f8eSpendingKeyset.keysetId)
        .shouldBeTrue()
      psbt2.isAppSignedWithKeyset(expectedSweepPsbts[1].sourceKeyset).shouldBeTrue()
    }
  }

  test("sign and broadcast - need hardware to sign") {
    val needsHwPsbt = PsbtMock.copyId("needs-hw")
    val needsAppPsbt = PsbtMock.copyId("needs-app")
    val expectedSweepPsbts =
      listOf(
        SweepPsbt(
          needsHwPsbt,
          SweepSignaturePlan.HardwareAndServer,
          SpendingKeysetMock,
          "bc1qtest"
        ),
        SweepPsbt(
          needsAppPsbt,
          SweepSignaturePlan.AppAndServer,
          PrivateSpendingKeysetMock,
          "bc1qtest"
        )
      )
    val totalFeeAmount = needsHwPsbt.fee.amount + needsAppPsbt.fee.amount
    val totalTransferAmount = needsHwPsbt.amountBtc + needsAppPsbt.amountBtc
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    stateMachine.testWithVirtualTime(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()

      val psbtsGeneratedData = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      psbtsGeneratedData.totalFeeAmount.shouldBe(totalFeeAmount)
      psbtsGeneratedData.totalTransferAmount.shouldBe(totalTransferAmount)
      psbtsGeneratedData.destinationAddress.shouldBe("bc1qtest")
      psbtsGeneratedData.startSweep()

      awaitItem().let {
        it.shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
        it.needsHwSign.shouldContainOnly(expectedSweepPsbts[0])

        // Provide hardware signed PSBTs
        val hwSignedPsbts = setOf(needsHwPsbt.copyBase64("hw-signed"))
        it.addHwSignedSweeps(hwSignedPsbts)
      }

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      val spendingWallet = spendingWallets[PrivateSpendingKeysetMock.localId].shouldNotBeNull()
      spendingWallet.signPsbtCalls.awaitItem()
        .shouldBeTypeOf<Psbt>()
        .id.shouldBe(expectedSweepPsbts[1].psbt.id)

      serverSigner.signWithSpecificKeysetCalls.awaitItem()
      serverSigner.signWithSpecificKeysetCalls.awaitItem()

      val psbt1 = bitcoinWalletService.broadcastedPsbts.value.single {
        it.id == expectedSweepPsbts[0].psbt.id
      }
      psbt1.base64.shouldContain("hw-signed")
      psbt1.isServerSignedWithKeyset(SpendingKeysetMock.f8eSpendingKeyset.keysetId).shouldBeTrue()

      val psbt2 = bitcoinWalletService.broadcastedPsbts.value.single {
        it.id == expectedSweepPsbts[1].psbt.id
      }
      psbt2.isAppSignedWithKeyset(PrivateSpendingKeysetMock).shouldBeTrue()
      psbt2.isServerSignedWithKeyset(PrivateSpendingKeysetMock.f8eSpendingKeyset.keysetId).shouldBeTrue()

      val sweepComplete = awaitItem().shouldBeTypeOf<SweepCompleteData>()
      sweepComplete.totalFeeAmount.shouldBe(totalFeeAmount)
      sweepComplete.totalTransferAmount.shouldBe(totalTransferAmount)
      sweepComplete.destinationAddress.shouldBe("bc1qtest")
    }
  }

  test("failed to server sign") {
    val expectedSweepPsbts = listOf(
      SweepPsbt(PsbtMock, SweepSignaturePlan.AppAndServer, SpendingKeysetMock, "bc1qtest")
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )
    val appSignedPsbtMock = PsbtMock.copyBase64("app-signed")
    serverSigner.signWithSpecificKeysetResult = Err(NetworkError(Error("Dang")))

    stateMachine.testWithVirtualTime(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      val walletForKeyset = spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
      walletForKeyset.signPsbtResult = Ok(appSignedPsbtMock)

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      val sweepFailedData = awaitItem().shouldBeTypeOf<SweepFailedData>()
      sweepFailedData.cause.shouldBeInstanceOf<NetworkingError>()

      walletForKeyset.signPsbtCalls.awaitItem().shouldBe(PsbtMock)
      serverSigner.signWithSpecificKeysetCalls.awaitItem()
        .shouldBeTypeOf<Pair<Psbt, *>>().first
        .shouldBeTypeOf<Psbt>()
    }
  }

  test("failed to broadcast") {
    val expectedSweepPsbts = listOf(
      SweepPsbt(PsbtMock, SweepSignaturePlan.AppAndServer, SpendingKeysetMock, "bc1qtest")
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )
    bitcoinWalletService.broadcastError = Generic(cause = Exception("Dang."), message = null)

    stateMachine.testWithVirtualTime(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      val walletForKeyset = spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
      walletForKeyset.signPsbtCalls.awaitItem().shouldBe(PsbtMock)
      serverSigner.signWithSpecificKeysetCalls.awaitItem()

      val sweepFailedData = awaitItem().shouldBeTypeOf<SweepFailedData>()
      sweepFailedData.cause.shouldBeInstanceOf<BdkError>()
    }
  }

  test("sweep attempted flag shows success even with no funds") {
    sweepService.prepareSweepResult = Ok(null)
    var proceedCount = 0

    stateMachine.test(
      props = SweepDataProps(
        hasAttemptedSweep = true,
        onAttemptSweep = {},
        keybox = KeyboxMock,
        onSuccess = { proceedCount++ }
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      val success = awaitItem().shouldBeTypeOf<SweepCompleteNoData>()
      success.proceed()
    }
    proceedCount.shouldBe(1)
  }

  test("sweep without attempted flag shows normal no funds flow") {
    sweepService.prepareSweepResult = Ok(null)

    // Test normal flow without completed flag
    stateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = KeyboxMock,
        onSuccess = {}
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<NoFundsFoundData>()
    }
  }

  test("private wallet migration with no funds auto progresses") {
    sweepService.prepareSweepResult = Ok(null)
    sweepService.sweepRequired.value = true
    var successCount = 0
    val onSuccessCompleted = CompletableDeferred<Unit>()

    stateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = KeyboxMock,
        sweepContext = SweepContext.PrivateWalletMigration,
        onSuccess = {
          successCount++
          onSuccessCompleted.complete(Unit)
        }
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      expectNoEvents()

      // Deterministically wait for onSuccess callback to complete
      onSuccessCompleted.await()
    }

    successCount.shouldBe(1)
    sweepService.sweepRequired.value.shouldBe(false)
  }

  test("w3 upgrade with no funds shows zero balance flow before proceeding") {
    sweepService.prepareSweepResult = Ok(null)
    sweepService.sweepRequired.value = true
    var successCount = 0

    stateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = KeyboxMock,
        sweepContext = SweepContext.W3Upgrade(replacedHardwareFingerprint = "old-fingerprint"),
        onSuccess = {
          successCount++
        }
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<NoFundsFoundData>().proceed()
    }

    successCount.shouldBe(1)
    sweepService.sweepRequired.value.shouldBe(false)
    deviceWipeEligibilityService.recordW3UpgradeSweepNotRequiredCalls.shouldBe(0)
  }

  test("w3 upgrade attempted sweep with no remaining funds does not overwrite tracked sweep status") {
    sweepService.prepareSweepResult = Ok(null)
    sweepService.sweepRequired.value = true

    stateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = true,
        onAttemptSweep = {},
        keybox = KeyboxMock,
        sweepContext = SweepContext.W3Upgrade(replacedHardwareFingerprint = "old-fingerprint"),
        onSuccess = {}
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<SweepCompleteNoData>()
    }

    deviceWipeEligibilityService.recordW3UpgradeSweepNotRequiredCalls.shouldBe(0)
    sweepService.sweepRequired.value.shouldBe(false)
  }

  test("w3 upgrade records broadcast txids after successful sweep") {
    val expectedSweepPsbts = listOf(
      SweepPsbt(
        PsbtMock.copyId("w3-sweep-1"),
        SweepSignaturePlan.AppAndHardware,
        SpendingKeysetMock,
        "bc1qtest"
      ),
      SweepPsbt(
        PsbtMock.copyId("w3-sweep-2"),
        SweepSignaturePlan.AppAndHardware,
        PrivateSpendingKeysetMock,
        "bc1qtest"
      )
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    stateMachine.testWithVirtualTime(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = KeyboxMock,
        sweepContext = SweepContext.W3Upgrade(replacedHardwareFingerprint = "old-fingerprint"),
        onSuccess = {}
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
        .addHwSignedSweeps(expectedSweepPsbts.map { it.psbt }.toSet())

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      awaitItem().shouldBeTypeOf<SweepCompleteData>()

      spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
        .signPsbtCalls.awaitItem().shouldBeTypeOf<Psbt>().id.shouldBe("w3-sweep-1")
      spendingWallets[PrivateSpendingKeysetMock.localId].shouldNotBeNull()
        .signPsbtCalls.awaitItem().shouldBeTypeOf<Psbt>().id.shouldBe("w3-sweep-2")
    }

    bitcoinWalletService.broadcastedPsbts.value
      .map { it.id }
      .shouldContainOnly("w3-sweep-1", "w3-sweep-2")
    deviceWipeEligibilityService.recordW3UpgradeSweepTxidsCalls
      .single()
      .shouldBe(setOf("w3-sweep-1", "w3-sweep-2"))
  }

  test("w3 upgrade records actual broadcast txids instead of prepared psbt ids") {
    val expectedSweepPsbts = listOf(
      SweepPsbt(
        PsbtMock.copyId("prepared-txid"),
        SweepSignaturePlan.AppAndHardware,
        SpendingKeysetMock,
        "bc1qtest"
      )
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )
    bitcoinWalletService.broadcastTransactionId = { psbt -> "broadcast-${psbt.id}" }

    stateMachine.testWithVirtualTime(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = KeyboxMock,
        sweepContext = SweepContext.W3Upgrade(replacedHardwareFingerprint = "old-fingerprint"),
        onSuccess = {}
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
        .addHwSignedSweeps(expectedSweepPsbts.map { it.psbt }.toSet())

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
      awaitItem().shouldBeTypeOf<SweepCompleteData>()

      spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
        .signPsbtCalls.awaitItem().shouldBeTypeOf<Psbt>().id.shouldBe("prepared-txid")
    }

    bitcoinWalletService.broadcastedPsbts.value.single().id.shouldBe("prepared-txid")
    deviceWipeEligibilityService.recordW3UpgradeSweepTxidsCalls
      .single()
      .shouldBe(setOf("broadcast-prepared-txid"))
  }

  test("w3 upgrade txid persistence failure after broadcast fails without blocking broadcast") {
    val expectedSweepPsbts = listOf(
      SweepPsbt(
        PsbtMock.copyId("w3-sweep"),
        SweepSignaturePlan.AppAndServer,
        SpendingKeysetMock,
        "bc1qtest"
      )
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )
    sweepService.sweepRequired.value = true
    deviceWipeEligibilityService.recordW3UpgradeSweepTxidsResult =
      Err(Error("txid persistence failed"))
    var sweepAttemptCounter = 0

    stateMachine.testWithVirtualTime(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = { sweepAttemptCounter++ },
        keybox = KeyboxMock,
        sweepContext = SweepContext.W3Upgrade(replacedHardwareFingerprint = "old-fingerprint"),
        onSuccess = {}
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
      val sweepFailedData = awaitItem().shouldBeTypeOf<SweepFailedData>()
      sweepFailedData.cause.message.shouldContain("txid persistence failed")

      deviceWipeEligibilityService.recordW3UpgradeSweepTxidsCalls.single()
        .shouldBe(setOf("w3-sweep"))
      val walletForKeyset = spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
      walletForKeyset.signPsbtCalls.awaitItem().shouldBe(expectedSweepPsbts.single().psbt)
      serverSigner.signWithSpecificKeysetCalls.awaitItem()
      bitcoinWalletService.broadcastedPsbts.value.single().id.shouldBe("w3-sweep")
      sweepAttemptCounter.shouldBe(1)
      sweepService.sweepRequired.value.shouldBe(true)
    }
  }

  test("recovery progress set immediately when sweep starts") {
    val expectedSweepPsbts = listOf(
      SweepPsbt(PsbtMock, SweepSignaturePlan.AppAndServer, SpendingKeysetMock, "bc1qtest")
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )
    var sweepAttemptCounter = 0

    stateMachine.test(
      props(
        onAttemptSweep = {
          sweepAttemptCounter++
        }
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      val psbtsGenerated = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      psbtsGenerated.startSweep()

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
      awaitItem().shouldBeTypeOf<SweepCompleteData>()

      spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
        .signPsbtCalls.awaitItem().shouldBe(PsbtMock)
      serverSigner.signWithSpecificKeysetCalls.awaitItem()
      sweepAttemptCounter.shouldBe(1)
    }
  }

  test("recovery progress set even when sweep fails during signing") {
    val expectedSweepPsbts = listOf(
      SweepPsbt(PsbtMock, SweepSignaturePlan.AppAndServer, SpendingKeysetMock, "bc1qtest")
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )
    serverSigner.signWithSpecificKeysetResult = Err(NetworkError(Error("Network failure")))

    stateMachine.testWithVirtualTime(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      // The app signing happens first, so we should have a wallet created
      val walletForKeyset = spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
      walletForKeyset.signPsbtCalls.awaitItem().shouldBe(PsbtMock)

      // Server signing should be attempted and fail
      serverSigner.signWithSpecificKeysetCalls.awaitItem()

      awaitItem().shouldBeTypeOf<SweepFailedData>()
    }
  }

  test("private wallet migration - single HW-signed PSBT avoids server") {
    val hwSignedPsbt = PsbtMock.copyId("hw-signed-migration").copyBase64("hw-signed-base64")
    val oldMultisigKeyset = SpendingKeysetMock
    val expectedSweepPsbts =
      listOf(
        SweepPsbt(hwSignedPsbt, SweepSignaturePlan.AppAndHardware, oldMultisigKeyset, "bc1qtest")
      )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    val migrationProps = SweepDataProps(
      hasAttemptedSweep = false,
      onAttemptSweep = {},
      keybox = KeyboxMock,
      sweepContext = SweepContext.PrivateWalletMigration,
      onSuccess = {}
    )

    stateMachine.testWithVirtualTime(migrationProps) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()

      val psbtsGeneratedData = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      psbtsGeneratedData.startSweep()

      val awaitingHwData = awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
      awaitingHwData.needsHwSign.shouldContainOnly(expectedSweepPsbts[0])

      // Hardware signs the PSBT
      awaitingHwData.addHwSignedSweeps(setOf(hwSignedPsbt))

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      // Verify app wallet signs the HW-signed PSBT (not server)
      val walletForOldKeyset = spendingWallets[oldMultisigKeyset.localId].shouldNotBeNull()
      walletForOldKeyset.signPsbtCalls.awaitItem()
        .shouldBeTypeOf<Psbt>()
        .base64.shouldContain("hw-signed-base64")

      serverSigner.signWithSpecificKeysetCalls.expectNoEvents()

      // Verify broadcast happens with app-signed PSBT
      val broadcastedPsbt = bitcoinWalletService.broadcastedPsbts.value.single()
      broadcastedPsbt.id.shouldBe(hwSignedPsbt.id)
      broadcastedPsbt.isAppSignedWithKeyset(oldMultisigKeyset).shouldBeTrue()

      awaitItem().shouldBeTypeOf<SweepCompleteData>()
    }
  }

  test("private wallet migration - multiple HW PSBTs all avoid server") {
    val hwPsbt1 = PsbtMock.copyId("hw-1").copyBase64("hw-signed-1")
    val hwPsbt2 = PsbtMock.copyId("hw-2").copyBase64("hw-signed-2")
    val keyset1 = SpendingKeysetMock
    val keyset2 = PrivateSpendingKeysetMock

    val expectedSweepPsbts =
      listOf(
        SweepPsbt(hwPsbt1, SweepSignaturePlan.AppAndHardware, keyset1, "bc1qtest"),
        SweepPsbt(hwPsbt2, SweepSignaturePlan.AppAndHardware, keyset2, "bc1qtest")
      )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    val migrationProps = SweepDataProps(
      hasAttemptedSweep = false,
      onAttemptSweep = {},
      keybox = KeyboxMock,
      sweepContext = SweepContext.PrivateWalletMigration,
      onSuccess = {}
    )

    stateMachine.testWithVirtualTime(migrationProps) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()

      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      val awaitingHwData = awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
      awaitingHwData.addHwSignedSweeps(setOf(hwPsbt1, hwPsbt2))

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      // Both wallets should sign their respective PSBTs
      val wallet1 = spendingWallets[keyset1.localId].shouldNotBeNull()
      wallet1.signPsbtCalls.awaitItem()
        .shouldBeTypeOf<Psbt>()
        .base64.shouldContain("hw-signed-1")

      val wallet2 = spendingWallets[keyset2.localId].shouldNotBeNull()
      wallet2.signPsbtCalls.awaitItem()
        .shouldBeTypeOf<Psbt>()
        .base64.shouldContain("hw-signed-2")

      serverSigner.signWithSpecificKeysetCalls.expectNoEvents()

      bitcoinWalletService.broadcastedPsbts.value.size.shouldBe(2)

      awaitItem().shouldBeTypeOf<SweepCompleteData>()
    }
  }

  test("private wallet migration - app wallet unavailable fails") {
    val hwSignedPsbt = PsbtMock.copyId("hw-signed").copyBase64("hw-signed")
    val expectedSweepPsbts =
      listOf(
        SweepPsbt(hwSignedPsbt, SweepSignaturePlan.AppAndHardware, SpendingKeysetMock, "bc1qtest")
      )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    // Break the app wallet provider
    val brokenWalletProvider = object : AppSpendingWalletProvider {
      override suspend fun getSpendingWallet(
        keyset: SpendingKeyset,
      ): Result<SpendingWallet, Throwable> {
        return Err(Exception("Wallet unavailable"))
      }

      override suspend fun getSpendingWallet(
        keybox: SoftwareKeybox,
      ): Result<SpendingWallet, Throwable> {
        TODO("Not needed")
      }
    }

    val brokenStateMachine = SweepDataStateMachineImpl(
      sweepService,
      serverSigner,
      brokenWalletProvider,
      bitcoinWalletService,
      deviceWipeEligibilityService,
      MinimumLoadingDuration(Duration.ZERO),
      sweepRoundRunner,
      sweepPerCoinFlag,
      featureFlagService
    )

    val migrationProps = SweepDataProps(
      hasAttemptedSweep = false,
      onAttemptSweep = {},
      keybox = KeyboxMock,
      sweepContext = SweepContext.PrivateWalletMigration,
      onSuccess = {}
    )

    brokenStateMachine.testWithVirtualTime(migrationProps) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      val awaitingHwData = awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
      awaitingHwData.addHwSignedSweeps(setOf(hwSignedPsbt))

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      val sweepFailedData = awaitItem().shouldBeTypeOf<SweepFailedData>()
      sweepFailedData.cause.message.shouldContain("Wallet unavailable")
    }
  }

  test("cancel hardware signing returns to PSBTs generated screen") {
    val needsHwPsbt = PsbtMock.copyId("needs-hw")
    val expectedSweepPsbts = listOf(
      SweepPsbt(
        needsHwPsbt,
        SweepSignaturePlan.HardwareAndServer,
        SpendingKeysetMock,
        "bc1qtest"
      )
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    stateMachine.testWithVirtualTime(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()

      val psbtsGeneratedData = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      psbtsGeneratedData.startSweep()

      val awaitingHwData = awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()

      // Cancel hardware signing (e.g., NFC failed or user backed out)
      awaitingHwData.cancelHwSign()

      // Should return to PSBTs generated screen to allow retry
      val psbtsGeneratedAgain = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      psbtsGeneratedAgain.totalFeeAmount.shouldBe(psbtsGeneratedData.totalFeeAmount)
      psbtsGeneratedAgain.totalTransferAmount.shouldBe(psbtsGeneratedData.totalTransferAmount)

      // User can retry
      psbtsGeneratedAgain.startSweep()
      awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
    }
  }

  test("private wallet migration - app signing fails") {
    val hwSignedPsbt = PsbtMock.copyId("hw-signed").copyBase64("hw-signed")
    val oldMultisigKeyset = SpendingKeysetMock
    val expectedSweepPsbts =
      listOf(
        SweepPsbt(hwSignedPsbt, SweepSignaturePlan.AppAndHardware, oldMultisigKeyset, "bc1qtest")
      )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    val migrationProps = SweepDataProps(
      hasAttemptedSweep = false,
      onAttemptSweep = {},
      keybox = KeyboxMock,
      sweepContext = SweepContext.PrivateWalletMigration,
      onSuccess = {}
    )

    stateMachine.testWithVirtualTime(migrationProps) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()

      // Configure wallet to fail on signing before generating PSBTs triggers wallet creation
      val wallet = spendingWallets.getOrPut(oldMultisigKeyset.localId) {
        SpendingWalletMock(turbines::create, oldMultisigKeyset.localId)
      }
      wallet.signPsbtResult = Err(Exception("Signing failed"))

      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
        .startSweep()

      val awaitingHwData = awaitItem().shouldBeTypeOf<AwaitingHardwareSignedSweepsData>()
      awaitingHwData.addHwSignedSweeps(setOf(hwSignedPsbt))

      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()

      wallet.signPsbtCalls.awaitItem()

      val sweepFailedData = awaitItem().shouldBeTypeOf<SweepFailedData>()
      sweepFailedData.cause.message.shouldContain("Signing failed")
    }
  }

  test("markSweepHandled called on successful sweep with data") {
    val expectedSweepPsbts = listOf(
      SweepPsbt(
        PsbtMock.copyId("app-1"),
        SweepSignaturePlan.AppAndServer,
        SpendingKeysetMock,
        "bc1qtest"
      )
    )
    sweepService.prepareSweepResult = Ok(
      Sweep(unsignedPsbts = expectedSweepPsbts.toSet())
    )

    // Set sweep required flag to true initially
    sweepService.sweepRequired.value = true

    stateMachine.test(props()) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()

      awaitItem().shouldBeTypeOf<PsbtsGeneratedData>().startSweep()
      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
      awaitItem().shouldBeTypeOf<SweepCompleteData>()

      // Consume wallet signing calls
      val walletForKeyset = spendingWallets[SpendingKeysetMock.localId].shouldNotBeNull()
      walletForKeyset.signPsbtCalls.awaitItem()
      serverSigner.signWithSpecificKeysetCalls.awaitItem()

      // Verify sweep flag was cleared
      sweepService.sweepRequired.value.shouldBe(false)
    }
  }

  test("markSweepHandled called on successful sweep without data") {
    sweepService.prepareSweepResult = Ok(null)

    // Set sweep required flag to true initially
    sweepService.sweepRequired.value = true

    stateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = true,
        onAttemptSweep = {},
        keybox = KeyboxMock,
        onSuccess = {}
      )
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<SweepCompleteNoData>()

      // Verify sweep flag was cleared
      sweepService.sweepRequired.value.shouldBe(false)
    }
  }
})

private fun Psbt.copyId(id: String) =
  Psbt(
    id = id,
    base64 = this.base64,
    fee = this.fee,
    vsize = this.vsize,
    numOfInputs = this.numOfInputs,
    amountSats = this.amountSats
  )

private fun Psbt.copyBase64(base64: String) =
  Psbt(
    id = this.id,
    base64 = base64,
    fee = this.fee,
    vsize = this.vsize,
    numOfInputs = this.numOfInputs,
    amountSats = this.amountSats
  )
