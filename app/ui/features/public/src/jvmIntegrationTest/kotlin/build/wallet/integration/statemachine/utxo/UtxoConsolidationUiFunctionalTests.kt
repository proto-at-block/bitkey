package build.wallet.integration.statemachine.utxo

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import bitkey.account.HardwareType
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.UtxoConsolidation
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.feature.flags.setBdk2Enabled
import build.wallet.money.BitcoinMoney.Companion.sats
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.moneyhome.MoneyHomeBodyModel
import build.wallet.statemachine.core.BodyModel
import build.wallet.statemachine.nfc.PromptSelectionFormBodyModel
import build.wallet.statemachine.send.hardwareconfirmation.HardwareConfirmationScreenModel
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcBodyModel
import build.wallet.statemachine.settings.SettingsBodyModel
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilScreenWithBody
import build.wallet.statemachine.ui.awaitUntilSheet
import build.wallet.statemachine.utxo.TapAndHoldToConsolidateUtxosBodyModel
import build.wallet.statemachine.utxo.UtxoConsolidationConfirmationModel
import build.wallet.statemachine.utxo.UtxoConsolidationTransactionSentModel
import build.wallet.testing.AppTester
import build.wallet.testing.AppTester.Companion.launchNewApp
import build.wallet.testing.ext.*
import build.wallet.testing.shouldBeOk
import build.wallet.testing.tags.TestTag.IsolatedTest
import com.github.michaelbull.result.getOrThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.TestScope
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.seconds

/**
 * UI-level functional tests for UTXO consolidation flows.
 *
 * Tests the complete user journey from MoneyHome → UTXO consolidation → NFC signing → success,
 * including W1 (single-tap) and W3 (two-tap with confirmation) hardware flows.
 */
class UtxoConsolidationUiFunctionalTests : FunSpec({

  // Tag the container as well: with -Dkotest.tags=IsolatedTest, Kotest skips untagged
  // containers without looking at the tags of their nested tests.
  context("W1 UTXO Consolidation").config(tags = setOf(IsolatedTest)) {
    test("complete consolidation flow with single tap")
      .config(tags = setOf(IsolatedTest)) {
        val app = launchAppWithUtxos(hardwareType = HardwareType.W1)

        app.appUiStateMachine.test(
          props = Unit,
          testTimeout = 30.seconds,
          turbineTimeout = 10.seconds
        ) {
          navigateToUtxoConsolidation()

          // Loading state
          awaitUntilBody<LoadingSuccessBodyModel>(
            matching = { it.state == LoadingSuccessBodyModel.State.Loading }
          )

          // Confirmation screen
          awaitUntilBody<UtxoConsolidationConfirmationModel> {
            balanceTitle.shouldBe("Wallet balance")
            onContinue()
          }

          // Tap & Hold sheet (rendered as bottom sheet over confirmation)
          awaitUntilSheet<TapAndHoldToConsolidateUtxosBodyModel> {
            onConsolidate()
          }

          // W1 NFC signing - single tap
          awaitUntilBody<SignTransactionNfcBodyModel>(
            matching = { it.status is SignTransactionNfcBodyModel.Status.Searching }
          )

          // Wait for success
          awaitUntilBody<SignTransactionNfcBodyModel>(
            matching = { it.status is SignTransactionNfcBodyModel.Status.Success }
          )

          // Broadcasting
          awaitUntilBody<LoadingSuccessBodyModel>(
            matching = { it.state == LoadingSuccessBodyModel.State.Loading }
          )

          // Success screen
          awaitUntilBody<UtxoConsolidationTransactionSentModel> {
            utxosCountConsolidated.shouldBe("3 → 1")
            onDone()
          }

          cancelAndIgnoreRemainingEvents()
        }

        // Verify consolidation was broadcast
        val spendingWallet = app.getActiveWallet()
        spendingWallet.transactions().test {
          spendingWallet.sync().shouldBeOk()
          // Wait deterministically for the consolidation transaction to appear
          val txs = awaitUntil { it.any { tx -> tx.transactionType == UtxoConsolidation } }
          // Should have a UTXO consolidation transaction
          val consolidationTx = txs.firstOrNull { it.transactionType == UtxoConsolidation }
          consolidationTx.shouldNotBeNull()
          // BDK2 publishes a new list on every sync, including the app's own periodic syncs.
          cancelAndIgnoreRemainingEvents()
        }

        // Clean up - return all funds to treasury
        app.returnFundsToTreasury()
      }
  }

  context("W3 UTXO Consolidation - Two-Tap Flow").config(tags = setOf(IsolatedTest)) {
    test("complete W3 consolidation flow with two taps and device confirmation")
      .config(tags = setOf(IsolatedTest)) {
        val app = launchAppWithUtxos(hardwareType = HardwareType.W3)

        app.appUiStateMachine.test(
          props = Unit,
          testTimeout = 30.seconds,
          turbineTimeout = 10.seconds
        ) {
          navigateToUtxoConsolidation()

          // Loading state
          awaitUntilBody<LoadingSuccessBodyModel>(
            matching = { it.state == LoadingSuccessBodyModel.State.Loading }
          )

          // Confirmation screen
          awaitUntilBody<UtxoConsolidationConfirmationModel> {
            balanceTitle.shouldBe("Wallet balance")
            onContinue()
          }

          // Tap & Hold sheet (rendered as bottom sheet over confirmation)
          awaitUntilSheet<TapAndHoldToConsolidateUtxosBodyModel> {
            onConsolidate()
          }

          // W3 First tap - searching for NFC
          awaitUntilBody<SignTransactionNfcBodyModel>(
            matching = { it.status is SignTransactionNfcBodyModel.Status.Searching }
          )

          // W3 shows emulated confirmation prompt after chunked transfer
          approveW3DeviceConfirmation()

          // W3 Second tap - searching for NFC again
          awaitUntilBody<SignTransactionNfcBodyModel>(
            matching = { it.status is SignTransactionNfcBodyModel.Status.Searching }
          )

          // Wait for success
          awaitUntilBody<SignTransactionNfcBodyModel>(
            matching = { it.status is SignTransactionNfcBodyModel.Status.Success }
          )

          // Broadcasting
          awaitUntilBody<LoadingSuccessBodyModel>(
            matching = { it.state == LoadingSuccessBodyModel.State.Loading }
          )

          // Success screen
          awaitUntilBody<UtxoConsolidationTransactionSentModel> {
            utxosCountConsolidated.shouldBe("3 → 1")
            onDone()
          }

          cancelAndIgnoreRemainingEvents()
        }

        // Verify consolidation was broadcast
        val spendingWallet = app.getActiveWallet()
        spendingWallet.transactions().test {
          spendingWallet.sync().shouldBeOk()
          // Wait deterministically for the consolidation transaction to appear
          val txs = awaitUntil { it.any { tx -> tx.transactionType == UtxoConsolidation } }
          // Should have a UTXO consolidation transaction
          val consolidationTx = txs.firstOrNull { it.transactionType == UtxoConsolidation }
          consolidationTx.shouldNotBeNull()
          // BDK2 publishes a new list on every sync, including the app's own periodic syncs.
          cancelAndIgnoreRemainingEvents()
        }

        // Clean up - return all funds to treasury
        app.returnFundsToTreasury()
      }

    test("W3 user denies device confirmation")
      .config(tags = setOf(IsolatedTest)) {
        val app = launchAppWithUtxos(hardwareType = HardwareType.W3)

        app.appUiStateMachine.test(
          props = Unit,
          testTimeout = 30.seconds,
          turbineTimeout = 10.seconds
        ) {
          navigateToUtxoConsolidation()

          // Loading state
          awaitUntilBody<LoadingSuccessBodyModel>(
            matching = { it.state == LoadingSuccessBodyModel.State.Loading }
          )

          // Confirmation screen
          awaitUntilBody<UtxoConsolidationConfirmationModel> {
            onContinue()
          }

          // Tap & Hold sheet (rendered as bottom sheet over confirmation)
          awaitUntilSheet<TapAndHoldToConsolidateUtxosBodyModel> {
            onConsolidate()
          }

          // W3 First tap
          awaitUntilBody<SignTransactionNfcBodyModel>(
            matching = { it.status is SignTransactionNfcBodyModel.Status.Searching }
          )

          // User denies on device
          denyW3DeviceConfirmation()

          // Should return to confirmation screen
          awaitUntilBody<UtxoConsolidationConfirmationModel> {
            balanceTitle.shouldBe("Wallet balance")
            onBack()
          }

          cancelAndIgnoreRemainingEvents()
        }

        // Verify no consolidation was broadcast
        val spendingWallet = app.getActiveWallet()
        spendingWallet.sync().shouldBeOk()
        // sync() publishes the refreshed list before it returns.
        spendingWallet.transactions().first()
          .count { it.transactionType == UtxoConsolidation }
          .shouldBe(0)

        // Clean up - return all funds to treasury
        app.returnFundsToTreasury()
      }
  }
})

/** Type alias for the turbine test context. */
private typealias TestContext = ReceiveTurbine<ScreenModel>

/**
 * Helper to navigate from MoneyHome to UTXO consolidation screen.
 */
private suspend fun TestContext.navigateToUtxoConsolidation() {
  // Wait for MoneyHome to be ready and navigate to settings
  awaitUntilBody<MoneyHomeBodyModel> {
    onSettings()
  }

  // Navigate through settings to UTXO consolidation
  // Click on the UTXO consolidation option in settings
  awaitUntilBody<SettingsBodyModel>(
    matching = {
      it.sectionModels.any { section ->
        section.rowModels.any { row -> row.title == "UTXO Consolidation" }
      }
    }
  ) {
    val consolidationRow = sectionModels
      .flatMap { it.rowModels }
      .first { it.title == "UTXO Consolidation" }
    consolidationRow.onClick()
  }
}

/**
 * Approves the W3 device confirmation prompt.
 */
private suspend fun TestContext.approveW3DeviceConfirmation() {
  awaitUntilScreenWithBody<BodyModel>(
    matchingScreen = { it.bottomSheetModel?.body is PromptSelectionFormBodyModel }
  ).let { (checkNotNull(it.bottomSheetModel).body as PromptSelectionFormBodyModel).onApprove() }
  awaitUntilBody<HardwareConfirmationScreenModel> { onConfirm() }
}

/**
 * Denies the W3 device confirmation prompt.
 */
private suspend fun TestContext.denyW3DeviceConfirmation() {
  awaitUntilScreenWithBody<BodyModel>(
    matchingScreen = { it.bottomSheetModel?.body is PromptSelectionFormBodyModel }
  ).let { (checkNotNull(it.bottomSheetModel).body as PromptSelectionFormBodyModel).onDeny() }
}

/**
 * Launches an app with multiple UTXOs ready for consolidation.
 */
private suspend fun TestScope.launchAppWithUtxos(hardwareType: HardwareType): AppTester {
  val app = launchNewApp()
  app.bdk2FeatureFlag.setBdk2Enabled(true)

  if (hardwareType == HardwareType.W3) {
    app.accountConfigService.setHardwareType(HardwareType.W3).getOrThrow()
  }

  app.onboardFullAccountWithFakeHardware()

  // Add multiple small UTXOs to create consolidation opportunity
  app.addSomeFunds(amount = sats(10_000L))
  app.addSomeFunds(amount = sats(10_000L))
  app.addSomeFunds(amount = sats(10_000L))

  // Wait for all UTXOs to be confirmed
  app.waitForFunds { it.total == sats(30_000L) }

  return app
}
