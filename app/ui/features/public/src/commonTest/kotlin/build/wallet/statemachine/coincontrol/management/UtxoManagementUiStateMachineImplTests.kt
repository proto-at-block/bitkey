package build.wallet.statemachine.coincontrol.management

import app.cash.turbine.plusAssign
import build.wallet.availability.AppFunctionalityServiceFake
import build.wallet.availability.AppFunctionalityStatus
import build.wallet.availability.EmergencyExitMode
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.metadata.CoinControlPreferenceFake
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.metadata.UtxoMetadataServiceFake
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.coincontrol.list.CoinListUiProps
import build.wallet.statemachine.coincontrol.list.CoinListUiStateMachine
import build.wallet.statemachine.coincontrol.management.UtxoManagementEventTrackerScreenId.UTXO_MANAGEMENT_UPDATE_ERROR
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilBodyMock
import build.wallet.statemachine.ui.awaitUntilScreenWithBody
import build.wallet.statemachine.ui.awaitUntilSheet
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.statemachine.ui.clickSecondaryButton
import build.wallet.statemachine.utxo.UtxoConsolidationProps
import build.wallet.statemachine.utxo.UtxoConsolidationUiStateMachine
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first

class UtxoManagementUiStateMachineImplTests : FunSpec({
  val coinControlFeatureFlag = CoinControlFeatureFlag(FeatureFlagDaoFake())
  val coinControlPreference = CoinControlPreferenceFake()
  val utxoMetadataService = UtxoMetadataServiceFake()
  val appFunctionalityService = AppFunctionalityServiceFake()
  val stateMachine = UtxoManagementUiStateMachineImpl(
    coinControlFeatureFlag = coinControlFeatureFlag,
    coinControlPreference = coinControlPreference,
    utxoMetadataService = utxoMetadataService,
    utxoConsolidationUiStateMachine = object : UtxoConsolidationUiStateMachine,
      ScreenStateMachineMock<UtxoConsolidationProps>("utxo-consolidation") {},
    coinListUiStateMachine = object : CoinListUiStateMachine,
      ScreenStateMachineMock<CoinListUiProps>("coin-list") {},
    appFunctionalityService = appFunctionalityService
  )

  val onBackCalls = turbines.create<Unit>("on back calls")
  val onConsolidationSuccessCalls = turbines.create<Unit>("on consolidation success calls")
  val onShowLabelsCalls = turbines.create<Unit>("on show labels calls")
  val props = UtxoManagementUiProps(
    account = FullAccountMock,
    onBack = { onBackCalls += Unit },
    onConsolidationSuccess = { onConsolidationSuccessCalls += Unit },
    onShowLabels = { onShowLabelsCalls += Unit }
  )

  beforeTest {
    coinControlFeatureFlag.setFlagValue(FeatureFlagValue.BooleanFlag(true))
    coinControlPreference.reset()
    utxoMetadataService.reset()
    appFunctionalityService.reset()
    utxoMetadataService.utxos.value = listOf(firstCoin, secondCoin, thirdCoin)
    utxoMetadataService.createLabel(name = "Savings", inheritsToChange = false)
    utxoMetadataService.createLabel(name = "Exchange", inheritsToChange = false)
  }

  suspend fun lock(vararg coins: BdkUtxo) {
    utxoMetadataService.setFrozen(coins.map { it.walletOutPoint }.toSet(), isFrozen = true)
  }

  test("with coin control off, the switch is off and the coin and label rows are hidden") {
    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel> {
        isCoinControlEnabled.shouldBeFalse()
        mainContentList.filterIsInstance<FormMainContentModel.DataList>().shouldBeEmpty()
        coinControlSection.switch.shouldNotBeNull().checked.shouldBeFalse()
      }
    }
  }

  test("with coin control on, shows how many coins and labels there are") {
    coinControlPreference.enabled.value = true

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        isCoinControlEnabled.shouldBeTrue()
        coinControlSection.switch.shouldNotBeNull().checked.shouldBeTrue()
        coinCountText.shouldBe("3")
        labelCountText.shouldBe("2")
        dataRows.map { it.title }.shouldContainExactly("Your UTXOs", "Labels")
        dataRows.map { it.sideText }.shouldContainExactly("3", "2")
        dataRow("Your UTXOs").onClick.shouldNotBeNull()
        dataRow("Labels").onClick.shouldNotBeNull()
      }
    }
  }

  test("the Labels row opens label management") {
    coinControlPreference.enabled.value = true

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel> {
        dataRow("Labels").onClick.shouldNotBeNull().invoke()
      }
      onShowLabelsCalls.awaitItem()
    }
  }

  test("turning coin control on saves it") {
    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(true)
      }
      awaitUntilBody<UtxoManagementBodyModel>(
        matching = { it.isCoinControlEnabled && !it.isCoinControlUpdating }
      ) {
        dataRows.map { it.title }.shouldContainExactly("Your UTXOs", "Labels")
      }
    }

    coinControlPreference.enabled.value.shouldBeTrue()
  }

  test("turning coin control off without locked coins saves it") {
    coinControlPreference.enabled.value = true

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilBody<UtxoManagementBodyModel>(
        matching = { !it.isCoinControlEnabled && !it.isCoinControlUpdating }
      )
    }

    coinControlPreference.enabled.value.shouldBeFalse()
  }

  test("turning coin control off clears locks on coins that aren't in the wallet") {
    coinControlPreference.enabled.value = true
    utxoMetadataService.setFrozen(setOf(missingOutPoint), isFrozen = true)

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      // None of the wallet's coins are locked, so there's nothing to confirm.
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingBody = { !it.isCoinControlEnabled && !it.isCoinControlUpdating },
        matchingScreen = { it.bottomSheetModel == null }
      )
    }

    utxoMetadataService.lockedOutPoints().shouldBeEmpty()
    coinControlPreference.enabled.value.shouldBeFalse()
  }

  test("if those locks can't be cleared, coin control stays on") {
    coinControlPreference.enabled.value = true
    utxoMetadataService.setFrozen(setOf(missingOutPoint), isFrozen = true)
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<FormBodyModel>(id = UTXO_MANAGEMENT_UPDATE_ERROR) {
        header.shouldNotBeNull().headline.shouldBe("We couldn't turn off coin control")
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        (body as UtxoManagementBodyModel).isCoinControlEnabled.shouldBeTrue()
      }
    }

    utxoMetadataService.lockedOutPoints().shouldContainExactly(missingOutPoint)
    coinControlPreference.enabled.value.shouldBeTrue()
  }

  test("turning coin control off with locked coins asks to unlock them, and Cancel keeps it on") {
    coinControlPreference.enabled.value = true
    lock(firstCoin, secondCoin)

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        lockedCount.shouldBe(2)
        header.shouldNotBeNull().sublineModel.shouldNotBeNull().string
          .shouldContain("2 UTXOs that are currently locked")
        clickSecondaryButton()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        (body as UtxoManagementBodyModel).isCoinControlEnabled.shouldBeTrue()
      }
    }

    coinControlPreference.enabled.value.shouldBeTrue()
    utxoMetadataService.lockedOutPoints()
      .shouldContainExactly(firstCoin.walletOutPoint, secondCoin.walletOutPoint)
  }

  test("the unlock sheet uses the singular for one locked coin") {
    coinControlPreference.enabled.value = true
    lock(firstCoin)

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        lockedCount.shouldBe(1)
        header.shouldNotBeNull().sublineModel.shouldNotBeNull().string
          .shouldContain("1 UTXO that is currently locked")
      }
    }
  }

  test("Unlock all and disable unlocks every coin and turns coin control off") {
    coinControlPreference.enabled.value = true
    lock(firstCoin, secondCoin)
    // A locked coin that isn't in the wallet right now is unlocked too.
    utxoMetadataService.setFrozen(setOf(missingOutPoint), isFrozen = true)

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingBody = { !it.isCoinControlEnabled },
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        (body as UtxoManagementBodyModel).dataRows.shouldBeEmpty()
      }
    }

    utxoMetadataService.lockedOutPoints().shouldBeEmpty()
    coinControlPreference.enabled.value.shouldBeFalse()
  }

  test("a failed unlock shows an error and leaves the coins locked and coin control on") {
    coinControlPreference.enabled.value = true
    lock(firstCoin, secondCoin)
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        clickPrimaryButton()
      }
      awaitUntilSheet<FormBodyModel>(id = UTXO_MANAGEMENT_UPDATE_ERROR) {
        header.shouldNotBeNull().headline.shouldBe("We couldn't unlock your coins")
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        (body as UtxoManagementBodyModel).isCoinControlEnabled.shouldBeTrue()
      }
    }

    utxoMetadataService.lockedOutPoints()
      .shouldContainExactly(firstCoin.walletOutPoint, secondCoin.walletOutPoint)
    coinControlPreference.enabled.value.shouldBeTrue()
  }

  test("if each unlock but the last is followed by a new lock, coin control still turns off") {
    coinControlPreference.enabled.value = true
    lock(firstCoin)
    // A sync locks a coin again after the first two unlocks, so the third clears the last lock.
    utxoMetadataService.locksAfterUnlocks.addLast(setOf(missingOutPoint))
    utxoMetadataService.locksAfterUnlocks.addLast(setOf(missingOutPoint))

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingBody = { !it.isCoinControlEnabled && !it.isCoinControlUpdating },
        matchingScreen = { it.bottomSheetModel == null }
      )
      // The last unlock's lock change can reach the screen after it shows off, which only
      // recomposes it.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.lockedOutPoints().shouldBeEmpty()
    coinControlPreference.enabled.value.shouldBeFalse()
  }

  test("if coins keep being locked again, the error says some may be unlocked") {
    coinControlPreference.enabled.value = true
    lock(firstCoin)
    repeat(3) { utxoMetadataService.locksAfterUnlocks.addLast(setOf(missingOutPoint)) }

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        clickPrimaryButton()
      }
      awaitUntilSheet<FormBodyModel>(id = UTXO_MANAGEMENT_UPDATE_ERROR) {
        header.shouldNotBeNull().headline.shouldBe("We couldn't unlock all your coins")
        header.shouldNotBeNull().sublineModel.shouldNotBeNull().string
          .shouldContain("Some of your coins may be unlocked")
      }
      // The last unlock's lock change can reach the screen after the error shows, which only
      // recomposes it.
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.lockedOutPoints().shouldContainExactly(missingOutPoint)
    coinControlPreference.enabled.value.shouldBeTrue()
  }

  test("if coin control can't be turned off after unlocking, the coins stay unlocked") {
    coinControlPreference.enabled.value = true
    lock(firstCoin)
    coinControlPreference.setError = Error("couldn't save")

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        clickPrimaryButton()
      }
      awaitUntilSheet<FormBodyModel>(id = UTXO_MANAGEMENT_UPDATE_ERROR) {
        header.shouldNotBeNull().headline.shouldBe("We couldn't turn off coin control")
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        val management = body as UtxoManagementBodyModel
        management.isCoinControlEnabled.shouldBeTrue()

        // With nothing locked, turning it off again goes straight to saving.
        coinControlPreference.setError = null
        management.onCoinControlChange(false)
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingBody = { !it.isCoinControlEnabled && !it.isCoinControlUpdating },
        matchingScreen = { it.bottomSheetModel == null }
      )
    }

    utxoMetadataService.lockedOutPoints().shouldBeEmpty()
    coinControlPreference.enabled.value.shouldBeFalse()
  }

  test("a failed save to turn coin control on shows an error and leaves it off") {
    coinControlPreference.setError = Error("couldn't save")

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(true)
      }
      awaitUntilSheet<FormBodyModel>(id = UTXO_MANAGEMENT_UPDATE_ERROR) {
        header.shouldNotBeNull().headline.shouldBe("We couldn't turn on coin control")
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        (body as UtxoManagementBodyModel).isCoinControlEnabled.shouldBeFalse()
      }
    }

    coinControlPreference.enabled.value.shouldBeFalse()
  }

  test("Start consolidation opens consolidation, and back returns") {
    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel> {
        onStartConsolidation()
      }
      awaitUntilBodyMock<UtxoConsolidationProps>("utxo-consolidation") {
        account.shouldBe(FullAccountMock)
        onConsolidationSuccess()
        onBack()
      }
      onConsolidationSuccessCalls.awaitItem()
      awaitUntilBody<UtxoManagementBodyModel>()
    }
  }

  test("Your UTXOs opens the coin list, and back returns") {
    coinControlPreference.enabled.value = true

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel> {
        dataRow("Your UTXOs").onClick.shouldNotBeNull().invoke()
      }
      awaitUntilBodyMock<CoinListUiProps>("coin-list") {
        onBack()
      }
      awaitUntilBody<UtxoManagementBodyModel>()
    }
  }

  test("back leaves the screen") {
    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel> {
        onBack.shouldNotBeNull().invoke()
      }
      // Leaving runs from an effect, so it's awaited while the screen is still composed.
      onBackCalls.awaitItem()
    }
  }

  test("with the preference off but coins locked, coin control shows as on") {
    // As after a restore, which brings back the locks but not this device's preference.
    lock(firstCoin)

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.coinCountText == "3" }) {
        isCoinControlEnabled.shouldBeTrue()
        dataRows.map { it.title }.shouldContainExactly("Your UTXOs", "Labels")
      }
    }
  }

  test("a lock on a coin that isn't in the wallet keeps coin control on") {
    utxoMetadataService.setFrozen(setOf(missingOutPoint), isFrozen = true)

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.coinCountText == "3" }) {
        isCoinControlEnabled.shouldBeTrue()
      }
    }
  }

  test("if the coins can't be read, coin control can still be turned on") {
    utxoMetadataService.readError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        isCoinControlEnabled.shouldBeFalse()
        onCoinControlChange(true)
      }
      awaitUntilBody<UtxoManagementBodyModel>(
        matching = { it.isCoinControlEnabled && !it.isCoinControlUpdating }
      ) {
        dataRows.map { it.title }.shouldContainExactly("Your UTXOs", "Labels")
      }
    }

    coinControlPreference.enabled.value.shouldBeTrue()
  }

  test("a coin locked after the screen showed the coins still asks to unlock it") {
    coinControlPreference.enabled.value = true

    stateMachine.test(props) {
      val shown = awaitUntilBody<UtxoManagementBodyModel>(
        matching = { !it.isCoinControlUpdating && it.coinCountText == "3" }
      )
      // Sync locks a coin before the screen shows it.
      lock(firstCoin)
      shown.onCoinControlChange(false)
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        lockedCount.shouldBe(1)
      }
    }

    coinControlPreference.enabled.value.shouldBeTrue()
    utxoMetadataService.lockedOutPoints().shouldContainExactly(firstCoin.walletOutPoint)
  }

  test("the coin rows wait for coin control to be saved as on") {
    val saved = CompletableDeferred<Unit>()
    coinControlPreference.setGate = saved

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(true)
      }
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.isCoinControlUpdating }) {
        isCoinControlEnabled.shouldBeTrue()
        dataRows.shouldBeEmpty()
      }
      saved.complete(Unit)
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        dataRows.map { it.title }.shouldContainExactly("Your UTXOs", "Labels")
      }
    }
  }

  test("consolidation doesn't open while coin control saves") {
    val saved = CompletableDeferred<Unit>()
    coinControlPreference.setGate = saved

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(true)
      }
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.isCoinControlUpdating }) {
        onStartConsolidation()
      }
      saved.complete(Unit)
      // Consolidation would have replaced this screen.
      awaitUntilBody<UtxoManagementBodyModel>(
        matching = { it.isCoinControlEnabled && !it.isCoinControlUpdating }
      )
    }
  }

  test("a lock synced while coin control turns on doesn't end the save early") {
    val saved = CompletableDeferred<Unit>()
    coinControlPreference.setGate = saved

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(true)
      }
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.isCoinControlUpdating })
      // The lock alone shows coin control as on, before the save finishes.
      lock(firstCoin)
      // Two label changes after it, so the screen has handled the lock by the second.
      utxoMetadataService.createLabel(name = "Rent", inheritsToChange = false)
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.labelCountText == "3" })
      utxoMetadataService.createLabel(name = "Travel", inheritsToChange = false)
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.labelCountText == "4" }) {
        isCoinControlUpdating.shouldBeTrue()
        dataRows.shouldBeEmpty()
      }
      saved.complete(Unit)
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        isCoinControlEnabled.shouldBeTrue()
      }
    }

    coinControlPreference.enabled.value.shouldBeTrue()
  }

  test("in Emergency Exit Mode, consolidation is off but coin control still works") {
    appFunctionalityService.status.value =
      AppFunctionalityStatus.LimitedFunctionality(cause = EmergencyExitMode)
    coinControlPreference.enabled.value = true
    lock(firstCoin)

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        isConsolidationAvailable.shouldBeFalse()
        consolidationSection.button.shouldNotBeNull().isEnabled.shouldBeFalse()
        onStartConsolidation()
        onCoinControlChange(false)
      }
      // Consolidation would have replaced this screen; unlocking still asks first.
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingBody = { !it.isCoinControlEnabled && !it.isCoinControlUpdating },
        matchingScreen = { it.bottomSheetModel == null }
      )
      cancelAndIgnoreRemainingEvents()
    }

    utxoMetadataService.lockedOutPoints().shouldBeEmpty()
  }

  test("back while coin control saves waits for the save, then leaves") {
    val saved = CompletableDeferred<Unit>()
    coinControlPreference.setGate = saved

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(true)
      }
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.isCoinControlUpdating }) {
        onBack.shouldNotBeNull().invoke()
      }
      onBackCalls.expectNoEvents()
      saved.complete(Unit)
      onBackCalls.awaitItem()
      // The saved value shows before the screen leaves.
      awaitUntilBody<UtxoManagementBodyModel>(
        matching = { it.isCoinControlEnabled && !it.isCoinControlUpdating }
      )
    }

    coinControlPreference.enabled.value.shouldBeTrue()
  }

  test("if the save fails after back, the screen stays to show the error") {
    val saved = CompletableDeferred<Unit>()
    coinControlPreference.setGate = saved
    coinControlPreference.setError = Error("couldn't save")

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(true)
      }
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.isCoinControlUpdating }) {
        onBack.shouldNotBeNull().invoke()
      }
      saved.complete(Unit)
      awaitUntilSheet<FormBodyModel>(id = UTXO_MANAGEMENT_UPDATE_ERROR) {
        header.shouldNotBeNull().headline.shouldBe("We couldn't turn on coin control")
      }
    }
    // The on back turbine fails the test if the screen left.
  }

  test("closing the unlock sheet while it unlocks keeps going, and an error still shows") {
    coinControlPreference.enabled.value = true
    lock(firstCoin)
    val saved = CompletableDeferred<Unit>()
    coinControlPreference.setGate = saved
    coinControlPreference.setError = Error("couldn't save")

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(false)
      }
      awaitUntilSheet<DisableCoinControlSheetBodyModel> {
        clickPrimaryButton()
      }
      // The system hides the sheet, then reports it closed.
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingScreen = {
          (it.bottomSheetModel?.body as? DisableCoinControlSheetBodyModel)?.isUnlocking == true
        }
      ) {
        bottomSheetModel.shouldNotBeNull().onClosed()
      }
      awaitUntilScreenWithBody<UtxoManagementBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        (body as UtxoManagementBodyModel).isCoinControlUpdating.shouldBeTrue()
      }
      saved.complete(Unit)
      awaitUntilSheet<FormBodyModel>(id = UTXO_MANAGEMENT_UPDATE_ERROR) {
        header.shouldNotBeNull().headline.shouldBe("We couldn't turn off coin control")
      }
    }
  }

  test("if the flag turns off while a change saves, the screen leaves once it's saved") {
    val saved = CompletableDeferred<Unit>()
    coinControlPreference.setGate = saved

    stateMachine.test(props) {
      awaitUntilBody<UtxoManagementBodyModel>(matching = { !it.isCoinControlUpdating }) {
        onCoinControlChange(true)
      }
      awaitUntilBody<UtxoManagementBodyModel>(matching = { it.isCoinControlUpdating })
      coinControlFeatureFlag.setFlagValue(FeatureFlagValue.BooleanFlag(false))
      awaitUntilBody<LoadingSuccessBodyModel>()
      onBackCalls.expectNoEvents()
      saved.complete(Unit)
      onBackCalls.awaitItem()
    }

    coinControlPreference.enabled.value.shouldBeTrue()
  }

  test("leaves the screen when coin control is disabled") {
    coinControlFeatureFlag.setFlagValue(FeatureFlagValue.BooleanFlag(false))

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel>()
      onBackCalls.awaitItem()
    }
  }
})

private val firstCoin = coin(vout = 0u)
private val secondCoin = coin(vout = 1u)
private val thirdCoin = coin(vout = 2u)
private val missingOutPoint = WalletUtxoOutPoint(txid = BitcoinTransactionId("f".repeat(64)), vout = 0u)

private val BdkUtxo.walletOutPoint: WalletUtxoOutPoint get() = outPoint.toWalletUtxoOutPoint()

private val UtxoManagementBodyModel.coinControlSection: UtxoManagementSectionModel
  get() = mainContentList
    .filterIsInstance<FormMainContentModel.CustomContent>()
    .map { it.item }
    .filterIsInstance<UtxoManagementSectionModel>()
    .single { it.key == "coin-control" }

private val UtxoManagementBodyModel.consolidationSection: UtxoManagementSectionModel
  get() = mainContentList
    .filterIsInstance<FormMainContentModel.CustomContent>()
    .map { it.item }
    .filterIsInstance<UtxoManagementSectionModel>()
    .single { it.key == "consolidation" }

private val UtxoManagementBodyModel.dataRows: List<FormMainContentModel.DataList.Data>
  get() = mainContentList.filterIsInstance<FormMainContentModel.DataList>().flatMap { it.items }

private fun UtxoManagementBodyModel.dataRow(title: String): FormMainContentModel.DataList.Data =
  dataRows.single { it.title == title }

private suspend fun UtxoMetadataServiceFake.lockedOutPoints(): Set<WalletUtxoOutPoint> =
  frozenOutPoints().first().value

private fun coin(vout: UInt) =
  BdkUtxo(
    outPoint = BdkOutPoint(txid = "a".repeat(64), vout = vout),
    txOut = BdkTxOut(
      value = 10_000u,
      scriptPubkey = BdkScriptMock(rawOutputScript = listOf(vout.toUByte()))
    ),
    isSpent = false
  )
