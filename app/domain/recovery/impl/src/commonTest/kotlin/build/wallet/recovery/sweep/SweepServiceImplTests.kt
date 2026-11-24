@file:OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)

package build.wallet.recovery.sweep

import app.cash.turbine.test
import build.wallet.account.AccountServiceFake
import build.wallet.activity.TransactionActivityOperations
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.KeyboxMock
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.bitkey.spending.SpendingKeysetMock
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.awaitNoEvents
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.recovery.sweep.SweepGenerator.SweepGeneratorError
import build.wallet.recovery.sweep.SweepGenerator.SweepGeneratorError.ErrorSyncingSpendingWallet
import build.wallet.recovery.sweep.SweepService.SweepError.NoFundsToSweep
import build.wallet.recovery.sweep.SweepService.SweepError.SweepGenerationFailed
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import build.wallet.worker.BackgroundStrategy
import build.wallet.worker.RefreshOperationFilter
import build.wallet.worker.RunStrategy
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.*
import kotlin.time.Duration.Companion.milliseconds

class SweepServiceImplTests : FunSpec({
  val sweepGenerator = SweepGeneratorMock()
  val accountService = AccountServiceFake()
  val appSessionManager = AppSessionManagerFake()

  val availableSweep = listOf(
    SweepPsbt(
      psbt = PsbtMock.copy(id = "app-1"),
      signaturePlan = SweepSignaturePlan.AppAndServer,
      sourceKeyset = SpendingKeysetMock,
      destinationAddress = "bc1qtest"
    )
  )

  val sweep1 = SweepPsbt(
    psbt = PsbtMock.copy(id = "app-1"),
    signaturePlan = SweepSignaturePlan.AppAndServer,
    sourceKeyset = SpendingKeysetMock,
    destinationAddress = "bc1qtest"
  )
  val sweep2 = SweepPsbt(
    psbt = PsbtMock.copy(id = "app-2"),
    signaturePlan = SweepSignaturePlan.AppAndServer,
    sourceKeyset = PrivateSpendingKeysetMock,
    destinationAddress = "bc1qtest"
  )
  val syncFrequency = 20.milliseconds

  fun service() =
    SweepServiceImpl(
      accountService = accountService,
      sweepGenerator = sweepGenerator,
      sweepSyncFrequency = SweepSyncFrequency(syncFrequency)
    )

  beforeTest {
    accountService.reset()
    appSessionManager.reset()
    sweepGenerator.reset()
  }

  test("prepareSweep returns null when there are no funds to sweep") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(emptyList())

    service().prepareSweep(KeyboxMock, SweepContext.InactiveWallet).shouldBeOk(null)
  }

  test("prepareSweep returns a sweep when there are funds to sweep") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(listOf(sweep1, sweep2))

    val sweep = service().prepareSweep(KeyboxMock, SweepContext.InactiveWallet).shouldBeOk().shouldNotBeNull()
    sweep.unsignedPsbts.shouldContainExactly(sweep1, sweep2)
  }

  test("prepareSweep returns error if sweep generation fails") {
    accountService.setActiveAccount(FullAccountMock)
    val error = SweepGeneratorError.FailedToListKeysets
    sweepGenerator.generateSweepResult = Err(error)

    service().prepareSweep(KeyboxMock, SweepContext.InactiveWallet).shouldBeErr(error)
  }

  test("sweep is false by default when sync is not running") {
    accountService.setActiveAccount(FullAccountMock)
    val service = service()

    service.sweepRequired.test {
      awaitItem().shouldBeFalse()

      sweepGenerator.generateSweepResult = Ok(availableSweep)
      delay(syncFrequency)
      awaitNoEvents()
    }
  }

  test("checking for sweeps generates an estimate so no destination address is revealed") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(availableSweep)

    service().checkForSweeps()

    sweepGenerator.generationContexts.shouldContainExactly(SweepGenerationContext.Estimate())
  }

  test("executeWork checks for sweeps with an estimate") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(availableSweep)
    val service = service()

    val backgroundScope = createBackgroundScope()
    backgroundScope.launch { service.executeWork() }
    service.sweepRequired.test {
      awaitUntil(true)
    }
    backgroundScope.cancel()

    sweepGenerator.generationContexts.first().shouldBe(SweepGenerationContext.Estimate())
  }

  test("prepareSweep still generates a real sweep") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(availableSweep)

    service().prepareSweep(KeyboxMock, SweepContext.InactiveWallet)

    sweepGenerator.generationContexts.shouldContainExactly(SweepGenerationContext.Real)
  }

  test("sweep is set to true on manual sync") {
    accountService.setActiveAccount(FullAccountMock)
    val service = service()

    val backgroundScope = createBackgroundScope()
    backgroundScope.launch {
      service.executeWork()
    }

    service.sweepRequired.test {
      awaitItem().shouldBeFalse()

      // disable sync
      backgroundScope.cancel()

      delay(syncFrequency)
      awaitNoEvents()

      sweepGenerator.generateSweepResult = Ok(availableSweep)

      service.checkForSweeps()
      awaitItem().shouldBeTrue()
    }
  }

  test("no sweeps available") {
    accountService.setActiveAccount(FullAccountMock)
    val service = service()

    createBackgroundScope().launch {
      service.executeWork()
    }

    service.sweepRequired.test {
      awaitItem().shouldBeFalse()

      sweepGenerator.generateSweepResult = Ok(emptyList())

      delay(syncFrequency)
      awaitNoEvents()

      service.checkForSweeps()
      awaitNoEvents()
    }
  }

  test("no update if unable to sync") {
    accountService.setActiveAccount(FullAccountMock)
    val service = service()

    createBackgroundScope().launch {
      service.executeWork()
    }

    service.sweepRequired.test {
      awaitItem().shouldBeFalse()

      sweepGenerator.generateSweepResult = Err(ErrorSyncingSpendingWallet(RuntimeException()))
      delay(syncFrequency)
      awaitNoEvents()

      service.checkForSweeps()
      awaitNoEvents()
    }
  }

  test("no update if there is no active account") {
    accountService.clear()
    sweepGenerator.generateSweepResult = Ok(availableSweep)
    val service = service()

    createBackgroundScope().launch {
      service.executeWork()
    }

    service.sweepRequired.test {
      awaitItem().shouldBeFalse()

      delay(syncFrequency)
      awaitNoEvents()

      service.checkForSweeps()
      awaitNoEvents()
    }
  }

  test("run strategy is defined as expected") {
    val service = service()

    service.runStrategy.shouldContainExactly(
      RunStrategy.Startup(),
      RunStrategy.Refresh(
        type = RefreshOperationFilter.Subset(TransactionActivityOperations)
      ),
      RunStrategy.Periodic(
        interval = syncFrequency,
        backgroundStrategy = BackgroundStrategy.Skip
      )
    )
  }

  test("markSweepHandled clears the sweep flag") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(availableSweep)
    val service = service()

    service.sweepRequired.test {
      awaitItem().shouldBeFalse()

      service.checkForSweeps()
      awaitItem().shouldBeTrue()

      service.markSweepHandled()
      awaitItem().shouldBeFalse()
    }
  }

  test("estimateSweepWithMockDestination returns fee amount when sweep is available") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(listOf(sweep1, sweep2))

    val result = service().estimateSweepWithMockDestination(KeyboxMock)

    val sweep = result.shouldBeOk()
    sweep.unsignedPsbts.shouldContainExactly(sweep1, sweep2)
    sweep.totalFeeAmount.shouldNotBeNull()
    sweepGenerator.generationContexts
      .shouldContainExactly(SweepGenerationContext.Estimate(includeActiveKeyset = true))
  }

  test("estimateSweepWithMockDestination returns NoFundsToSweep when no funds to sweep") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(emptyList())

    val result = service().estimateSweepWithMockDestination(KeyboxMock)

    result.shouldBeErrOfType<NoFundsToSweep>()
  }

  test("estimateSweepWithMockDestination returns SweepGenerationFailed if sweep generation fails") {
    accountService.setActiveAccount(FullAccountMock)
    val error = SweepGeneratorError.FailedToListKeysets
    sweepGenerator.generateSweepResult = Err(error)

    val result = service().estimateSweepWithMockDestination(KeyboxMock)

    result.shouldBeErrOfType<SweepGenerationFailed>()
      .cause.shouldBe(error)
  }

  test("estimateSweepToActiveKeyset returns sweep when inactive keyset funds are available") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(listOf(sweep1, sweep2))

    val result = service().estimateSweepToActiveKeyset(KeyboxMock)

    val sweep = result.shouldBeOk()
    sweep.unsignedPsbts.shouldContainExactly(sweep1, sweep2)
    sweep.totalFeeAmount.shouldNotBeNull()
    sweepGenerator.generationContexts.shouldContainExactly(SweepGenerationContext.Estimate())
  }

  test("estimateSweepToActiveKeyset returns NoFundsToSweep when inactive keysets have no funds") {
    accountService.setActiveAccount(FullAccountMock)
    sweepGenerator.generateSweepResult = Ok(emptyList())

    val result = service().estimateSweepToActiveKeyset(KeyboxMock)

    result.shouldBeErrOfType<NoFundsToSweep>()
  }

  test("estimateSweepToActiveKeyset returns SweepGenerationFailed if sweep generation fails") {
    accountService.setActiveAccount(FullAccountMock)
    val error = SweepGeneratorError.FailedToListKeysets
    sweepGenerator.generateSweepResult = Err(error)

    val result = service().estimateSweepToActiveKeyset(KeyboxMock)

    result.shouldBeErrOfType<SweepGenerationFailed>()
      .cause.shouldBe(error)
  }
})
