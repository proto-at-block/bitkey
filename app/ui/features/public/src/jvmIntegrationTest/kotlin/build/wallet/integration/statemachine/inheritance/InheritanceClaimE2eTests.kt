package build.wallet.integration.statemachine.inheritance

import bitkey.account.HardwareType
import build.wallet.analytics.events.screen.context.AuthKeyRotationEventTrackerScreenIdContext
import build.wallet.analytics.events.screen.id.InactiveAppEventTrackerScreenId
import build.wallet.feature.flags.setBdk2Enabled
import build.wallet.integration.statemachine.inheritance.robots.*
import build.wallet.integration.statemachine.recovery.cloud.screenDecideIfShouldRotate
import build.wallet.money.BitcoinMoney
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.inheritance.*
import build.wallet.statemachine.inheritance.claims.complete.EmptyBenefactorWalletScreenModel
import build.wallet.statemachine.inheritance.claims.complete.InheritanceTransferConfirmationScreenModel
import build.wallet.statemachine.inheritance.claims.complete.InheritanceTransferSuccessScreenModel
import build.wallet.statemachine.moneyhome.MoneyHomeBodyModel
import build.wallet.statemachine.settings.SettingsBodyModel
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilSheet
import build.wallet.statemachine.ui.robots.advanceUntilScreenWithBody
import build.wallet.testing.AppTester
import build.wallet.testing.AppTester.Companion.launchLegacyWalletApp
import build.wallet.testing.AppTester.Companion.launchNewApp
import build.wallet.testing.ext.*
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.TestScope
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeTypeOf
import kotlin.time.Duration.Companion.seconds

class InheritanceClaimE2eTests : FunSpec({
  testAcrossWalletModes("Start Inheritance Claim") { apps ->
    apps.advanceThroughClaimStart()

    // Assert that Claim enters pending state:
    apps.beneficiary.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.beneficiary.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
      )
    ) {
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single { it.title == apps.benefactor.name }.secondaryText == "Claim pending"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }
  }

  testAcrossWalletModes("Complete Inheritance Claim") { apps ->
    completeInheritanceClaim(apps)
  }

  testAcrossWalletModes("Complete Inheritance Claim with BDK2", bdk2Enabled = true) { apps ->
    completeInheritanceClaim(apps)
  }

  test("Retried Inheritance Claim includes funds received after an earlier attempt [BDK2]") {
    val benefactorApp = launchNewApp(executeWorkers = false)
    val beneficiaryApp = launchNewApp(cloudBackupStore = benefactorApp.cloudBackupStore)
    benefactorApp.bdk2FeatureFlag.setBdk2Enabled(true)
    beneficiaryApp.bdk2FeatureFlag.setBdk2Enabled(true)
    val apps = setupInheritanceBetween(
      benefactorApp = benefactorApp,
      beneficiaryApp = beneficiaryApp
    )
    apps.benefactor.app.addSomeFunds(
      amount = BitcoinMoney.sats(10_000L),
      waitForConfirmation = true
    )
    apps.advanceThroughClaimStart()
    apps.skipDelayPeriod()

    // The first attempt syncs the claim's wallet, then the beneficiary backs out.
    transferInheritance(apps, completeTransfer = false)

    // Funds land on an address the benefactor's wallet reveals, which the claim's wallet has
    // never seen.
    apps.benefactor.app.addSomeFunds(
      amount = BitcoinMoney.sats(10_000L),
      waitForConfirmation = true
    )

    transferInheritance(apps, completeTransfer = true)

    apps.beneficiary.app.waitForFunds { it.total.isPositive }
    apps.benefactor.app.waitForFunds { it.total.value.isZero() }

    apps.beneficiary.app.returnFundsToTreasury()
  }

  test("Complete Inheritance Claim [private -> legacy]") {
    val benefactorApp = launchNewApp(executeWorkers = false)
    val beneficiaryApp = launchLegacyWalletApp(
      cloudBackupStore = benefactorApp.cloudBackupStore
    )
    val apps = setupInheritanceBetween(
      benefactorApp = benefactorApp,
      beneficiaryApp = beneficiaryApp
    )

    completeInheritanceClaim(apps)
  }

  test("Complete Inheritance Claim [W3 -> W3]") {
    val apps = launchInheritanceApps(
      benefactorHardwareType = HardwareType.W3,
      beneficiaryHardwareType = HardwareType.W3
    )

    completeInheritanceClaim(apps)
    apps.benefactor.app.assertActiveHardwareType(HardwareType.W3)
    apps.beneficiary.app.assertActiveHardwareType(HardwareType.W3)
  }

  test("Start Inheritance Claim [W3 -> W3]") {
    val apps = launchInheritanceApps(
      benefactorHardwareType = HardwareType.W3,
      beneficiaryHardwareType = HardwareType.W3
    )
    apps.advanceThroughClaimStart()

    // Assert that Claim enters pending state:
    apps.beneficiary.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.beneficiary.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
      )
    ) {
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single { it.title == apps.benefactor.name }.secondaryText == "Claim pending"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }

    apps.benefactor.app.assertActiveHardwareType(HardwareType.W3)
    apps.beneficiary.app.assertActiveHardwareType(HardwareType.W3)
  }

  test("Beneficiary cancels inheritance claim [W3 -> W3]") {
    val apps = launchInheritanceApps(
      benefactorHardwareType = HardwareType.W3,
      beneficiaryHardwareType = HardwareType.W3
    )
    apps.advanceThroughClaimStart()

    apps.beneficiary.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.beneficiary.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
      )
    ) {
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single { it.title == apps.benefactor.name }.secondaryText == "Claim pending"
        }
      ) {
        benefactors.items.single { it.title == apps.benefactor.name }
          .trailingAccessory
          .shouldBeInstanceOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }
      awaitUntilSheet<ManageInheritanceContactBodyModel>(
        matching = { it.claimControls is ManageInheritanceContactBodyModel.ClaimControls.Cancel }
      ) {
        claimControls.shouldBeInstanceOf<ManageInheritanceContactBodyModel.ClaimControls.Cancel>()
          .onClick()
      }
      awaitUntilSheet<DestructiveInheritanceActionBodyModel> {
        onPrimaryClick()
      }
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single { it.title == apps.benefactor.name }.secondaryText == "Active"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }

    apps.benefactor.app.assertActiveHardwareType(HardwareType.W3)
    apps.beneficiary.app.assertActiveHardwareType(HardwareType.W3)
  }

  test("Benefactor cancels inheritance claim [W3 -> W3]") {
    val apps = launchInheritanceApps(
      benefactorHardwareType = HardwareType.W3,
      beneficiaryHardwareType = HardwareType.W3
    )
    apps.advanceThroughClaimStart()

    apps.benefactor.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.benefactor.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
      )
    ) {
      apps.benefactor.app.claimsRepository.syncServerClaims()
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.beneficiaries.items.any { it.title == apps.beneficiary.name } &&
            model.beneficiaries.items.single {
              it.title == apps.beneficiary.name
            }.secondaryText == "Claim pending"
        }
      ) {
        beneficiaries.items.single { it.title == apps.beneficiary.name }
          .trailingAccessory
          .shouldBeInstanceOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }
      awaitUntilSheet<ManageInheritanceContactBodyModel>(
        matching = { it.claimControls is ManageInheritanceContactBodyModel.ClaimControls.Cancel }
      ) {
        claimControls.shouldBeInstanceOf<ManageInheritanceContactBodyModel.ClaimControls.Cancel>()
          .onClick()
      }
      advanceUntilScreenWithBody<ManagingInheritanceBodyModel>(
        stopCondition = { model ->
          model.beneficiaries.items.any { it.title == apps.beneficiary.name } &&
            model.beneficiaries.items.single { it.title == apps.beneficiary.name }.secondaryText == "Active"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }

    apps.benefactor.app.assertActiveHardwareType(HardwareType.W3)
    apps.beneficiary.app.assertActiveHardwareType(HardwareType.W3)
  }

  test("Complete Inheritance Claim -- empty wallet [W3 -> W3]") {
    val apps = launchInheritanceApps(
      benefactorHardwareType = HardwareType.W3,
      beneficiaryHardwareType = HardwareType.W3
    )
    apps.advanceThroughClaimStart()
    apps.skipDelayPeriod()

    apps.beneficiary.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.beneficiary.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
      )
    ) {
      apps.beneficiary.app.claimsRepository.syncServerClaims()
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single {
              it.title == apps.benefactor.name
            }.secondaryText == "Claim approved"
        }
      ) {
        benefactors.items.single { it.title == apps.benefactor.name }
          .trailingAccessory
          .shouldBeInstanceOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }
      awaitUntilSheet<ManageInheritanceContactBodyModel>(
        matching = { it.claimControls is ManageInheritanceContactBodyModel.ClaimControls.Complete }
      ) {
        claimControls.shouldBeInstanceOf<ManageInheritanceContactBodyModel.ClaimControls.Complete>()
          .onClick()
      }
      advanceUntilScreenWithBody<EmptyBenefactorWalletScreenModel>()
        .onClose()
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single {
              it.title == apps.benefactor.name
            }.secondaryText == "Claim approved"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }

    apps.benefactor.app.assertActiveHardwareType(HardwareType.W3)
    apps.beneficiary.app.assertActiveHardwareType(HardwareType.W3)
  }

  testAcrossWalletModes("Complete Inheritance Claim -- empty wallet") { apps ->
    apps.advanceThroughClaimStart()
    apps.skipDelayPeriod()

    apps.beneficiary.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.beneficiary.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
      )
    ) {
      apps.beneficiary.app.claimsRepository.syncServerClaims()
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single {
              it.title == apps.benefactor.name
            }.secondaryText == "Claim approved"
        }
      ) {
        benefactors.items.single { it.title == apps.benefactor.name }
          .trailingAccessory
          .shouldBeInstanceOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }
      awaitUntilSheet<ManageInheritanceContactBodyModel>(
        matching = { it.claimControls is ManageInheritanceContactBodyModel.ClaimControls.Complete }
      ) {
        claimControls.shouldBeInstanceOf<ManageInheritanceContactBodyModel.ClaimControls.Complete>()
          .onClick()
      }
      advanceUntilScreenWithBody<EmptyBenefactorWalletScreenModel>()
        .onClose()
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single {
              it.title == apps.benefactor.name
            }.secondaryText == "Claim approved"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }
  }

  testAcrossWalletModes("Beneficiary cancels inheritance claim") { apps ->
    apps.advanceThroughClaimStart()

    apps.beneficiary.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.beneficiary.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
      )
    ) {
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single { it.title == apps.benefactor.name }.secondaryText == "Claim pending"
        }
      ) {
        benefactors.items.single { it.title == apps.benefactor.name }
          .trailingAccessory
          .shouldBeInstanceOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }
      awaitUntilSheet<ManageInheritanceContactBodyModel>(
        matching = { it.claimControls is ManageInheritanceContactBodyModel.ClaimControls.Cancel }
      ) {
        claimControls.shouldBeInstanceOf<ManageInheritanceContactBodyModel.ClaimControls.Cancel>()
          .onClick()
      }
      awaitUntilSheet<DestructiveInheritanceActionBodyModel> {
        onPrimaryClick()
      }
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single { it.title == apps.benefactor.name }.secondaryText == "Active"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }
  }

  testAcrossWalletModes("Benefactor cancels inheritance claim") { apps ->
    apps.advanceThroughClaimStart()

    apps.benefactor.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.benefactor.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
      )
    ) {
      apps.benefactor.app.claimsRepository.syncServerClaims()
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.beneficiaries.items.any { it.title == apps.beneficiary.name } &&
            model.beneficiaries.items.single {
              it.title == apps.beneficiary.name
            }.secondaryText == "Claim pending"
        }
      ) {
        beneficiaries.items.single { it.title == apps.beneficiary.name }
          .trailingAccessory
          .shouldBeInstanceOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }
      awaitUntilSheet<ManageInheritanceContactBodyModel>(
        matching = { it.claimControls is ManageInheritanceContactBodyModel.ClaimControls.Cancel }
      ) {
        claimControls.shouldBeInstanceOf<ManageInheritanceContactBodyModel.ClaimControls.Cancel>()
          .onClick()
      }
      advanceUntilScreenWithBody<ManagingInheritanceBodyModel>(
        stopCondition = { model ->
          model.beneficiaries.items.any { it.title == apps.beneficiary.name } &&
            model.beneficiaries.items.single { it.title == apps.beneficiary.name }.secondaryText == "Active"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("Beneficiary key rotation during claim") {
    val apps = launchInheritanceApps()
    apps.advanceThroughClaimStart()
    apps.beneficiary.app.appUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = Unit
    ) {
      awaitUntilBody<MoneyHomeBodyModel> {
        trailingToolbarAccessoryModel.shouldBeTypeOf<ToolbarAccessoryModel.IconAccessory>()
          .model.onClick.invoke()
      }

      awaitUntilBody<SettingsBodyModel> {
        val mobileDevicesRow = sectionModels.firstNotNullOfOrNull { section ->
          section.rowModels.firstOrNull {
            it.title.equals("Mobile devices", ignoreCase = true)
          }
        }

        mobileDevicesRow.shouldNotBeNull()
          .onClick.invoke()
      }

      screenDecideIfShouldRotate {
        eventTrackerContext shouldBe AuthKeyRotationEventTrackerScreenIdContext.SETTINGS
        this.primaryButton.shouldNotBeNull().onClick.invoke()
      }

      awaitUntilBody<LoadingSuccessBodyModel>(InactiveAppEventTrackerScreenId.ROTATING_AUTH) {
        eventTrackerContext shouldBe AuthKeyRotationEventTrackerScreenIdContext.SETTINGS
      }

      awaitUntilBody<FormBodyModel>(InactiveAppEventTrackerScreenId.SUCCESSFULLY_ROTATED_AUTH) {
        eventTrackerContext shouldBe AuthKeyRotationEventTrackerScreenIdContext.SETTINGS
        this.primaryButton.shouldNotBeNull().onClick.invoke()
      }

      awaitUntilBody<SettingsBodyModel> {
        onBack()
      }

      awaitUntilBody<MoneyHomeBodyModel>()
      cancelAndIgnoreRemainingEvents()
    }
    apps.beneficiary.app.inheritanceManagementUiStateMachine.test(
      turbineTimeout = 60.seconds,
      props = InheritanceManagementUiProps(
        account = apps.beneficiary.account(),
        selectedTab = ManagingInheritanceTab.Beneficiaries,
        onBack = { error("No exit calls expected") },
        onGoToUtxoConsolidation = { }
      )
    ) {
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single { it.title == apps.benefactor.name }.secondaryText == "Claim pending"
        }
      ) {
        this.benefactors.items.single { it.title == apps.benefactor.name }
          .trailingAccessory.shouldBeInstanceOf<ListItemAccessory.ButtonAccessory>()
          .model.onClick()
      }
      awaitUntilSheet<ManageInheritanceContactBodyModel> {
        this.claimControls.shouldBeInstanceOf<ManageInheritanceContactBodyModel.ClaimControls.Cancel>()
          .onClick()
      }
      awaitUntilSheet<DestructiveInheritanceActionBodyModel> {
        this.primaryButton.shouldNotBeNull().onClick()
      }
      awaitUntilBody<ManagingInheritanceBodyModel>(
        matching = { model ->
          model.benefactors.items.any { it.title == apps.benefactor.name } &&
            model.benefactors.items.single { it.title == apps.benefactor.name }.secondaryText == "Active"
        }
      )
      cancelAndIgnoreRemainingEvents()
    }
  }
})

private fun FunSpec.testAcrossWalletModes(
  name: String,
  bdk2Enabled: Boolean = false,
  block: suspend TestScope.(InheritanceTestApps) -> Unit,
) {
  testWithTwoApps(
    name = name,
    app1Factory = { mode ->
      launchBenefactorForMode(mode).also { it.bdk2FeatureFlag.setBdk2Enabled(bdk2Enabled) }
    },
    app2Factory = { app1, mode ->
      launchBeneficiaryForMode(app1, mode).also { it.bdk2FeatureFlag.setBdk2Enabled(bdk2Enabled) }
    }
  ) { benefactorApp, beneficiaryApp ->
    val apps = setupInheritanceBetween(
      benefactorApp = benefactorApp,
      beneficiaryApp = beneficiaryApp
    )
    block(apps)
  }
}

private suspend fun TestScope.launchBenefactorForMode(mode: AppMode): AppTester =
  when (mode) {
    AppMode.Legacy -> launchLegacyWalletApp(executeWorkers = false)
    AppMode.Private -> launchNewApp(executeWorkers = false)
  }

private suspend fun TestScope.launchBeneficiaryForMode(
  benefactorApp: AppTester,
  mode: AppMode,
): AppTester =
  when (mode) {
    AppMode.Legacy -> launchLegacyWalletApp(cloudBackupStore = benefactorApp.cloudBackupStore)
    AppMode.Private -> launchNewApp(
      cloudBackupStore = benefactorApp.cloudBackupStore
    )
  }

private suspend fun TestScope.completeInheritanceClaim(apps: InheritanceTestApps) {
  apps.benefactor.app.addSomeFunds(
    amount = BitcoinMoney.sats(10_000L),
    waitForConfirmation = true
  )
  apps.advanceThroughClaimStart()
  apps.skipDelayPeriod()

  transferInheritance(apps, completeTransfer = true)

  apps.beneficiary.app.waitForFunds { it.total.isPositive }
  apps.benefactor.app.waitForFunds { it.total.value.isZero() }

  apps.beneficiary.app.returnFundsToTreasury()
}

/**
 * Opens the approved claim's transfer confirmation. Completes the transfer if [completeTransfer],
 * otherwise backs out of the confirmation screen.
 */
private suspend fun TestScope.transferInheritance(
  apps: InheritanceTestApps,
  completeTransfer: Boolean,
) {
  apps.beneficiary.app.inheritanceManagementUiStateMachine.test(
    turbineTimeout = 60.seconds,
    props = InheritanceManagementUiProps(
      account = apps.beneficiary.account(),
      selectedTab = ManagingInheritanceTab.Beneficiaries,
      onBack = { error("No exit calls expected") },
      onGoToUtxoConsolidation = { error("No UTXO consolidation expected") }
    )
  ) {
    apps.beneficiary.app.claimsRepository.syncServerClaims()
    awaitUntilBody<ManagingInheritanceBodyModel>(
      matching = { model ->
        model.benefactors.items.any { it.title == apps.benefactor.name } &&
          model.benefactors.items.single {
            it.title == apps.benefactor.name
          }.secondaryText == "Claim approved"
      }
    ) {
      benefactors.items.single { it.title == apps.benefactor.name }
        .trailingAccessory
        .shouldBeInstanceOf<ListItemAccessory.ButtonAccessory>()
        .model
        .onClick()
    }
    awaitUntilSheet<ManageInheritanceContactBodyModel>(
      matching = { it.claimControls is ManageInheritanceContactBodyModel.ClaimControls.Complete }
    ) {
      claimControls.shouldBeInstanceOf<ManageInheritanceContactBodyModel.ClaimControls.Complete>()
        .onClick()
    }
    if (!completeTransfer) {
      awaitUntilBody<InheritanceTransferConfirmationScreenModel> {
        onBack()
      }
      cancelAndIgnoreRemainingEvents()
      return@test
    }
    awaitUntilBody<InheritanceTransferConfirmationScreenModel> {
      onTransfer()
    }
    awaitUntilBody<InheritanceTransferSuccessScreenModel> {
      onDone()
    }
    awaitUntilBody<ManagingInheritanceBodyModel>(
      matching = { model ->
        model.benefactors.items.any { it.title == apps.benefactor.name } &&
          model.benefactors.items.single {
            it.title == apps.benefactor.name
          }.secondaryText == "Claim approved"
      }
    )
    cancelAndIgnoreRemainingEvents()
  }
}
