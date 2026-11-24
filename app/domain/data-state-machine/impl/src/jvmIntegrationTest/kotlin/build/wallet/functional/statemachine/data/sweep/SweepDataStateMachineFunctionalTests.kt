package build.wallet.functional.statemachine.data.sweep

import build.wallet.bitcoin.wallet.watchingWalletIdentifier
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.feature.isEnabled
import build.wallet.logging.logTesting
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.platform.data.databasesDir
import build.wallet.statemachine.core.test
import build.wallet.statemachine.data.recovery.sweep.SweepData.GeneratingPsbtsData
import build.wallet.statemachine.data.recovery.sweep.SweepData.NoFundsFoundData
import build.wallet.statemachine.data.recovery.sweep.SweepData.PsbtsGeneratedData
import build.wallet.statemachine.data.recovery.sweep.SweepData.SigningAndBroadcastingSweepsData
import build.wallet.statemachine.data.recovery.sweep.SweepData.SweepCompleteData
import build.wallet.statemachine.data.recovery.sweep.SweepDataProps
import build.wallet.testing.AppTester
import build.wallet.testing.ext.createLostHardwareKeyset
import build.wallet.testing.ext.getActiveWallet
import build.wallet.testing.ext.onboardFullAccountWithFakeHardware
import build.wallet.testing.ext.returnFundsToTreasury
import build.wallet.testing.ext.setupMobilePay
import build.wallet.testing.ext.testForBdk1AndBdk2
import build.wallet.testing.ext.testForLegacyAndPrivateWallet
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.getOrThrow
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.nondeterministic.eventuallyConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.coroutines.flow.first
import java.io.File
import kotlin.time.Duration.Companion.seconds

class SweepDataStateMachineFunctionalTests : FunSpec({
  // Legacy/Private wallet mode tests (existing)
  testForLegacyAndPrivateWallet("sweep funds for account with no inactive keysets and recovered app key") { app ->
    val account = app.onboardFullAccountWithFakeHardware()
    app.sweepDataStateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = account.keybox,
        onSuccess = {}
      ),
      turbineTimeout = 20.seconds
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<NoFundsFoundData>()
    }
  }

  testForLegacyAndPrivateWallet("sweep funds for account with no inactive keysets and recovered hardware key") { app ->
    val account = app.onboardFullAccountWithFakeHardware()
    app.sweepDataStateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = account.keybox,
        onSuccess = {}
      ),
      turbineTimeout = 20.seconds
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<NoFundsFoundData>()
    }
  }

  /**
   * This test
   * - Creates a new keybox
   * - Creates an inactive keyset (it pretends to be an old keyset
   *     that we rotated out of)
   * - Funds the inactive keyset using the treasury
   * - Does a sweep
   * - Checks that there's a balance in the active keybox
   * - Send the remaining money back to the treasury
   */
  testForLegacyAndPrivateWallet("sweep funds for lost hw recovery", isIsolatedTest = true) { app ->
    val account = app.onboardFullAccountWithFakeHardware()
    val keyboxWithNewKeyset = app.createLostHardwareKeyset(account)
    val lostKeyset = keyboxWithNewKeyset.newKeyset
    val wallet = app.appSpendingWalletProvider.getSpendingWallet(lostKeyset).getOrThrow()

    val funding = app.treasuryWallet.fund(wallet, BitcoinMoney.sats(10_000))
    logTesting { "Funded ${funding.depositAddress.address}" }

    app.setupMobilePay(FiatMoney.usd(100.0))

    app.sweepDataStateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = keyboxWithNewKeyset.keybox,
        onSuccess = {}
      ),
      testTimeout = 60.seconds,
      turbineTimeout = 10.seconds
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      val psbtsGeneratedData = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      psbtsGeneratedData.startSweep()
      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
      awaitItem().shouldBeTypeOf<SweepCompleteData>()

      val activeWallet = app.getActiveWallet()

      eventually(
        eventuallyConfig {
          duration = 20.seconds
          interval = 1.seconds
          initialDelay = 1.seconds
        }
      ) {
        activeWallet.sync().shouldBeOk()
        activeWallet.balance().first()
          .total
          .shouldBe(BitcoinMoney.sats(10_000) - psbtsGeneratedData.totalFeeAmount)
      }
    }

    app.returnFundsToTreasury()
  }

  // BDK version matrix tests
  testForBdk1AndBdk2("sweep funds for account with no inactive keysets and recovered app key") { app ->
    val account = app.onboardFullAccountWithFakeHardware()
    app.sweepDataStateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = account.keybox,
        onSuccess = {}
      ),
      turbineTimeout = 20.seconds
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<NoFundsFoundData>()
    }
  }

  testForBdk1AndBdk2("sweep funds for account with no inactive keysets and recovered hardware key") { app ->
    val account = app.onboardFullAccountWithFakeHardware()
    app.sweepDataStateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = account.keybox,
        onSuccess = {}
      ),
      turbineTimeout = 20.seconds
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      awaitItem().shouldBeTypeOf<NoFundsFoundData>()
    }
  }

  testForBdk1AndBdk2("sweep funds for lost hw recovery", isIsolatedTest = true) { app ->
    val account = app.onboardFullAccountWithFakeHardware()
    val keyboxWithNewKeyset = app.createLostHardwareKeyset(account)
    val lostKeyset = keyboxWithNewKeyset.newKeyset
    val wallet = app.appSpendingWalletProvider.getSpendingWallet(lostKeyset).getOrThrow()

    val funding = app.treasuryWallet.fund(wallet, BitcoinMoney.sats(10_000))
    logTesting { "Funded ${funding.depositAddress.address}" }

    app.setupMobilePay(FiatMoney.usd(100.0))

    app.sweepDataStateMachine.test(
      SweepDataProps(
        hasAttemptedSweep = false,
        onAttemptSweep = {},
        keybox = keyboxWithNewKeyset.keybox,
        onSuccess = {}
      ),
      // A BDK2 sweep full-scans the old keyset, which takes several seconds even on regtest.
      testTimeout = 120.seconds,
      turbineTimeout = 30.seconds
    ) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      val psbtsGeneratedData = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      app.hasBdk2SweepSourceWallet(lostKeyset).shouldBe(app.bdk2FeatureFlag.isEnabled())
      psbtsGeneratedData.startSweep()
      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
      awaitItem().shouldBeTypeOf<SweepCompleteData>()

      val activeWallet = app.getActiveWallet()

      eventually(
        eventuallyConfig {
          duration = 20.seconds
          interval = 1.seconds
          initialDelay = 1.seconds
        }
      ) {
        activeWallet.sync().shouldBeOk()
        activeWallet.balance().first()
          .total
          .shouldBe(BitcoinMoney.sats(10_000) - psbtsGeneratedData.totalFeeAmount)
      }
    }

    app.returnFundsToTreasury()
  }

  /**
   * After its first sync, a BDK2 wallet only re-checks addresses it has already revealed. This pays
   * a second coin to the old keyset's next address after the sweep has scanned that keyset once,
   * through a different wallet instance, so the sweep only finds it by looking past the revealed
   * addresses.
   */
  testForBdk1AndBdk2(
    "sweep finds a coin paid to an old address after the old keyset was first scanned",
    isIsolatedTest = true
  ) { app ->
    val account = app.onboardFullAccountWithFakeHardware()
    val keyboxWithNewKeyset = app.createLostHardwareKeyset(account)
    val lostKeyset = keyboxWithNewKeyset.newKeyset
    val wallet = app.appSpendingWalletProvider.getSpendingWallet(lostKeyset).getOrThrow()
    val props = SweepDataProps(
      hasAttemptedSweep = false,
      onAttemptSweep = {},
      keybox = keyboxWithNewKeyset.keybox,
      onSuccess = {}
    )

    app.treasuryWallet.fund(wallet, BitcoinMoney.sats(10_000))
    app.setupMobilePay(FiatMoney.usd(100.0))

    app.sweepDataStateMachine.test(props, testTimeout = 120.seconds, turbineTimeout = 30.seconds) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      val psbtsGeneratedData = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      (psbtsGeneratedData.totalTransferAmount + psbtsGeneratedData.totalFeeAmount)
        .shouldBe(BitcoinMoney.sats(10_000))
    }

    // More than the first coin, so funding waits until this coin reaches the wallet.
    app.treasuryWallet.fund(wallet, BitcoinMoney.sats(15_000))

    app.sweepDataStateMachine.test(props, testTimeout = 120.seconds, turbineTimeout = 30.seconds) {
      awaitItem().shouldBeTypeOf<GeneratingPsbtsData>()
      val psbtsGeneratedData = awaitItem().shouldBeTypeOf<PsbtsGeneratedData>()
      (psbtsGeneratedData.totalTransferAmount + psbtsGeneratedData.totalFeeAmount)
        .shouldBe(BitcoinMoney.sats(25_000))
      psbtsGeneratedData.startSweep()
      awaitItem().shouldBeTypeOf<SigningAndBroadcastingSweepsData>()
      awaitItem().shouldBeTypeOf<SweepCompleteData>()
    }

    app.returnFundsToTreasury()
  }
})

/**
 * Whether the BDK2 wallet the sweep reads an old keyset through exists. BDK2 wallets persist to
 * `<identifier>-bdk.db`, while BDK1 wallets are in memory in JVM tests, so the file only appears
 * when the sweep reads the keyset with BDK2.
 */
private fun AppTester.hasBdk2SweepSourceWallet(keyset: SpendingKeyset): Boolean =
  File(fileDirectoryProvider.databasesDir(), "${keyset.watchingWalletIdentifier}-bdk.db").exists()
