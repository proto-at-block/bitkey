package build.wallet.statemachine.coincontrol.detail

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.plusAssign
import bitkey.account.AccountConfigServiceFake
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.BlockTime
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.OutputAddressDecoderFake
import build.wallet.bitcoin.blockchain.BitcoinBlockchainMock
import build.wallet.bitcoin.metadata.CoinControlGateFake
import build.wallet.bitcoin.metadata.UtxoLabelId
import build.wallet.bitcoin.metadata.UtxoMetadataService
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.metadata.UtxoMetadataServiceFake
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.bitcoin.transactions.BitcoinTransactionFake
import build.wallet.bitcoin.transactions.BitcoinTransactionReceive
import build.wallet.bitcoin.transactions.BitcoinTransactionSend
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.StringFlag
import build.wallet.feature.flags.CoinSlideToLock
import build.wallet.feature.flags.CoinSlideToLockFeatureFlag
import build.wallet.money.currency.USD
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryFake
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.exchange.ExchangeRateServiceFake
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.statemachine.coincontrol.detail.CoinDetailEventTrackerScreenId.COIN_DETAIL_LOAD_ERROR
import build.wallet.statemachine.coincontrol.detail.CoinDetailEventTrackerScreenId.COIN_DETAIL_UPDATE_ERROR
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.root.ChainTipRefreshInterval
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilScreenWithBody
import build.wallet.statemachine.ui.awaitUntilSheet
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.statemachine.ui.clickSecondaryButton
import build.wallet.time.DateTimeFormatterMock
import build.wallet.time.TimeZoneProviderMock
import build.wallet.ui.app.coincontrol.CoinLockSliderModel
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.milliseconds

class CoinDetailUiStateMachineImplTests : FunSpec({
  val utxoMetadataService = UtxoMetadataServiceFake()
  val coinControlGate = CoinControlGateFake()
  val bitcoinBlockchain = BitcoinBlockchainMock(turbines::create)
  val outputAddressDecoder = OutputAddressDecoderFake()
  val currencyConverter = CurrencyConverterFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val coinSlideToLockFeatureFlag = CoinSlideToLockFeatureFlag(featureFlagDao)
  fun stateMachine(service: UtxoMetadataService) = CoinDetailUiStateMachineImpl(
    utxoMetadataService = service,
    coinControlGate = coinControlGate,
    moneyDisplayFormatter = MoneyDisplayFormatterFake,
    dateTimeFormatter = DateTimeFormatterMock(),
    timeZoneProvider = TimeZoneProviderMock(),
    bitcoinBlockchain = bitcoinBlockchain,
    chainTipRefreshInterval = ChainTipRefreshInterval(10.milliseconds),
    accountConfigService = AccountConfigServiceFake(),
    outputAddressDecoder = outputAddressDecoder,
    exchangeRateService = ExchangeRateServiceFake(),
    fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryFake(USD),
    currencyConverter = currencyConverter,
    coinSlideToLockFeatureFlag = coinSlideToLockFeatureFlag
  )
  val stateMachine = stateMachine(utxoMetadataService)

  val onBackCalls = turbines.create<Unit>("on back calls")

  fun props(utxo: BdkUtxo) =
    CoinDetailUiProps(
      outPoint = utxo.outPoint.toWalletUtxoOutPoint(),
      onBack = { onBackCalls += Unit }
    )

  suspend fun frozenOutPoints() = utxoMetadataService.frozenOutPoints().first().value

  suspend fun labelNamesOf(utxo: BdkUtxo) =
    utxoMetadataService.walletUtxos().first().value.shouldNotBeNull().all
      .single { it.outPoint == utxo.outPoint.toWalletUtxoOutPoint() }
      .labels.map { it.name }

  beforeTest {
    utxoMetadataService.reset()
    bitcoinBlockchain.reset()
    bitcoinBlockchain.latestBlockHeight = Ok(CHAIN_TIP_HEIGHT)
    outputAddressDecoder.reset()
    outputAddressDecoder.addresses[confirmedCoin.txOut.scriptPubkey.rawOutputScript] = ADDRESS
    currencyConverter.reset()
    currencyConverter.conversionRate = 100_000.0
    coinControlGate.reset()
    featureFlagDao.reset()
    // Most tests here are of the slide to lock. The ones for the switch turn it off.
    coinSlideToLockFeatureFlag.setFlagValue(StringFlag(CoinSlideToLock.SliderAndPadlock.flagValue))
    utxoMetadataService.utxos.value = listOf(confirmedCoin, pendingCoin)
    utxoMetadataService.transactions.value = listOf(confirmedTransaction, BitcoinTransactionFake)
  }

  test("shows an unlocked, unlabeled coin's amounts, address, date and confirmations") {
    stateMachine.test(props(confirmedCoin)) {
      awaitBody<LoadingSuccessBodyModel>()
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.confirmationsText != null }) {
        amountText.shouldBe("$30.00")
        secondaryAmountText.shouldBe("₿30,000")
        titleText.shouldBe("Received")
        address.shouldBe(ADDRESS.address)
        createdByText.shouldBe("cccc...cccc")
        receivedText.shouldBe("date-time")
        // Confirmed at height 995 with the tip at 1,000.
        confirmationsText.shouldBe("6 confirmations")
        labelNames.shouldBeEmpty()
        isLocked.shouldBeFalse()
        isLockUpdating.shouldBeFalse()
      }
    }
  }

  test("a coin from a send is titled as its change") {
    utxoMetadataService.transactions.value = listOf(
      BitcoinTransactionSend.copy(
        id = confirmedTransaction.id,
        confirmationStatus = confirmedTransaction.confirmationStatus
      ),
      BitcoinTransactionFake
    )

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        titleText.shouldBe("Change")
      }
    }
  }

  test("shows a labeled coin's labels in the order they were created") {
    val savings = utxoMetadataService.createLabel("Savings").value
    val nonKyc = utxoMetadataService.createLabel("Non-KYC").value
    utxoMetadataService.setLabels(
      outPoint = confirmedCoin.outPoint.toWalletUtxoOutPoint(),
      labelIds = setOf(nonKyc.id, savings.id)
    )

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        labelNames.shouldContainExactly("Savings", "Non-KYC")
      }
    }
  }

  test("shows a locked coin with the lock on") {
    utxoMetadataService.setFrozen(setOf(confirmedCoin.outPoint.toWalletUtxoOutPoint()), true)

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        isLocked.shouldBeTrue()
        lockSlider().isLocked.shouldBeTrue()
      }
    }
  }

  test("shows an unconfirmed coin as pending with no confirmations") {
    stateMachine.test(props(pendingCoin)) {
      awaitUntilBody<CoinDetailBodyModel> {
        receivedText.shouldBe("Pending")
        confirmationsText.shouldBeNull()
        // Without an address, the coin is identified by its transaction and output.
        address.shouldBeNull()
        outputText.shouldBe("${TX_PREFIX}...${TX_SUFFIX}:0")
      }
      bitcoinBlockchain.latestBlockHeightReadCount.first { it >= 1 }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a confirmed coin without its transaction reads as confirmed, with its confirmations") {
    utxoMetadataService.transactions.value = emptyList()
    utxoMetadataService.utxos.value = listOf(confirmedCoin.copy(confirmationHeight = 995))

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        receivedText.shouldBe("Confirmed")
        confirmationsText.shouldBe("6 confirmations")
      }
    }
  }

  test("leaves out confirmations while the tip can't be read") {
    bitcoinBlockchain.latestBlockHeight = Err(BdkError.Generic(Exception("offline"), null))

    stateMachine.test(props(confirmedCoin)) {
      awaitUntilBody<CoinDetailBodyModel> {
        confirmationsText.shouldBeNull()
      }
      bitcoinBlockchain.latestBlockHeightReadCount.first { it >= 2 }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("amounts are in bitcoin when there's no exchange rate") {
    currencyConverter.conversionRate = null

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        amountText.shouldBe("₿30,000")
        secondaryAmountText.shouldBeNull()
      }
    }
  }

  test("with slide to lock off, the lock is a switch and Done leaves") {
    coinSlideToLockFeatureFlag.setFlagValue(StringFlag(CoinSlideToLock.Off.flagValue))

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        slideToLock.shouldBe(CoinSlideToLock.Off)
        preFooterContentList.shouldBeEmpty()
        lockSwitch().run {
          checked.shouldBeFalse()
          onCheckedChange(true)
        }
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLocked && !it.isLockUpdating }) {
        lockSwitch().checked.shouldBeTrue()
        clickPrimaryButton()
      }
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldContainExactly(confirmedCoin.outPoint.toWalletUtxoOutPoint())
  }

  test("with the slider on, it takes the place of the switch and Done, without the padlock") {
    coinSlideToLockFeatureFlag.setFlagValue(StringFlag(CoinSlideToLock.Slider.flagValue))

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        primaryButton.shouldBeNull()
        lockSwitchOrNull().shouldBeNull()
        lockSlider().run {
          isLocked.shouldBeFalse()
          showsPadlock.shouldBeFalse()
        }
      }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("with the slider and padlock on, the slider builds the padlock") {
    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        primaryButton.shouldBeNull()
        lockSwitchOrNull().shouldBeNull()
        lockSlider().showsPadlock.shouldBeTrue()
      }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("locking a coin saves it right away") {
    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLocked && !it.isLockUpdating })
      // The save ends, and the coin list catches up, just after the switch shows the saved lock.
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldContainExactly(confirmedCoin.outPoint.toWalletUtxoOutPoint())
  }

  test("unlocking a coin asks to confirm, then saves it") {
    utxoMetadataService.setFrozen(setOf(confirmedCoin.outPoint.toWalletUtxoOutPoint()), true)

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(false)
      }
      awaitUnlockSheet().clickPrimaryButton()
      awaitUntilBody<CoinDetailBodyModel>(matching = { !it.isLocked && !it.isLockUpdating })
      // The save ends, and the coin list catches up, just after the switch shows the saved lock.
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldBeEmpty()
  }

  test("canceling the unlock keeps the coin locked") {
    utxoMetadataService.setFrozen(setOf(confirmedCoin.outPoint.toWalletUtxoOutPoint()), true)

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(false)
      }
      awaitUnlockSheet().clickSecondaryButton()
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().run {
          isLocked.shouldBeTrue()
          isConfirmingUnlock.shouldBeFalse()
          lockSlider().isConfirmingUnlock.shouldBeFalse()
        }
      }
    }

    frozenOutPoints().shouldContainExactly(confirmedCoin.outPoint.toWalletUtxoOutPoint())
  }

  test("a lock that can't be saved shows an error and leaves the coin unlocked") {
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilSheet<FormBodyModel>(id = COIN_DETAIL_UPDATE_ERROR) {
        header?.headline.shouldBe("We couldn't lock this coin")
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().run {
          isLocked.shouldBeFalse()
          isLockUpdating.shouldBeFalse()
        }
      }
      // The save ends just after its result shows, which can emit the screen once more.
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldBeEmpty()
  }

  test("the label sheet assigns the labels the customer checks") {
    val savings = utxoMetadataService.createLabel("Savings").value
    utxoMetadataService.createLabel("Non-KYC")
    utxoMetadataService.setLabels(confirmedCoin.outPoint.toWalletUtxoOutPoint(), setOf(savings.id))

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.map { it.name }.shouldContainExactly("Savings", "Non-KYC")
        labels.map { it.isSelected }.shouldContainExactly(true, false)
        // Two taps before the sheet updates both count.
        labels[0].onToggle()
        labels[1].onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(
        matching = { sheet -> sheet.labels.map { it.isSelected } == listOf(false, true) }
      ) {
        clickPrimaryButton()
      }
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingBody = { it.labelNames == listOf("Non-KYC") },
        matchingScreen = { it.bottomSheetModel == null }
      )
      // The save ends just after its result shows, which can emit the screen once more.
      cancelAndIgnoreRemainingEvents()
    }

    labelNamesOf(confirmedCoin).shouldContainExactly("Non-KYC")
  }

  test("closing the label sheet without saving keeps the coin's labels") {
    val savings = utxoMetadataService.createLabel("Savings").value
    utxoMetadataService.setLabels(confirmedCoin.outPoint.toWalletUtxoOutPoint(), setOf(savings.id))

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { !it.labels.single().isSelected }) {
        onBack.shouldNotBeNull().invoke()
      }
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().labelNames.shouldContainExactly("Savings")
      }
    }

    labelNamesOf(confirmedCoin).shouldContainExactly("Savings")
  }

  test("the label sheet says when there are no labels") {
    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.shouldBeEmpty()
        header?.headline.shouldBe("Label your UTXO")
        primaryButton?.text.shouldBe("Done")
        // Label management isn't linked from here yet.
        toolbar.shouldBeNull()
      }
    }
  }

  test("the label sheet opens label management when the caller links to it") {
    utxoMetadataService.createLabel("Savings")
    val onManageLabelsCalls = turbines.create<Unit>("on manage labels calls")

    stateMachine.test(
      props(confirmedCoin).copy(onManageLabels = { onManageLabelsCalls += Unit })
    ) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        header?.headline.shouldBe("Manage labels")
        toolbar.shouldNotBeNull().trailingAccessory
          .shouldBeInstanceOf<ToolbarAccessoryModel.ButtonAccessory>()
          .model.run {
            text.shouldBe("Edit")
            onClick()
          }
      }
      onManageLabelsCalls.awaitItem()
    }
  }

  test("labels that can't be saved show an error") {
    utxoMetadataService.createLabel("Savings")

    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected }) {
        clickPrimaryButton()
      }
      awaitUntilSheet<FormBodyModel>(id = COIN_DETAIL_UPDATE_ERROR) {
        header?.headline.shouldBe("We couldn't save this coin's labels")
        clickPrimaryButton()
      }
      // The sheet comes back with the customer's choice, so they can try again.
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().isSelected.shouldBeTrue()
        isSaving.shouldBeFalse()
      }
      // The save ends just after its result shows, which can emit the screen once more.
      cancelAndIgnoreRemainingEvents()
    }

    labelNamesOf(confirmedCoin).shouldBeEmpty()
  }

  test("a label sheet the system closes while saving keeps saving, and reopens as it was") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.createLabel("Savings")

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected }) {
        clickPrimaryButton()
      }
      var closeSheet: (() -> Unit)? = null
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = {
          (it.bottomSheetModel?.body as? CoinLabelsSheetBodyModel)?.isSaving == true
        }
      ) {
        closeSheet = bottomSheetModel.shouldNotBeNull().onClosed
      }
      // A swipe or a tap outside hides the sheet before it reports closing.
      closeSheet.shouldNotBeNull().invoke()
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().isSelected.shouldBeTrue()
        isSaving.shouldBeTrue()
      }

      service.gate.complete(Unit)
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingBody = { it.labelNames == listOf("Savings") },
        matchingScreen = { it.bottomSheetModel == null }
      )
      cancelAndIgnoreRemainingEvents()
    }

    labelNamesOf(confirmedCoin).shouldContainExactly("Savings")
  }

  test("labels that fail to save after the system closed their sheet show an error") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.createLabel("Savings")
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected }) {
        clickPrimaryButton()
      }
      var closeSheet: (() -> Unit)? = null
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = {
          (it.bottomSheetModel?.body as? CoinLabelsSheetBodyModel)?.isSaving == true
        }
      ) {
        closeSheet = bottomSheetModel.shouldNotBeNull().onClosed
      }
      closeSheet.shouldNotBeNull().invoke()
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      )

      service.gate.complete(Unit)
      awaitUntilSheet<FormBodyModel>(id = COIN_DETAIL_UPDATE_ERROR) {
        header?.headline.shouldBe("We couldn't save this coin's labels")
      }
      cancelAndIgnoreRemainingEvents()
    }

    labelNamesOf(confirmedCoin).shouldBeEmpty()
  }

  test("leaves the screen when the coin is spent") {
    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail()
      utxoMetadataService.utxos.value = listOf(pendingCoin)
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("back leaves the screen") {
    stateMachine.test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onBack()
      }
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("leaving while a lock saves waits for it, so the lock isn't lost") {
    val service = SaveGate(utxoMetadataService)

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating }) {
        onBack()
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLeaving }) {
        lockSlider().isEnabled.shouldBeFalse()
      }
      onBackCalls.expectNoEvents()

      service.gate.complete(Unit)
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldContainExactly(confirmedCoin.outPoint.toWalletUtxoOutPoint())
  }

  test("a saved lock frees the slider even when the coin list doesn't show it") {
    val service = SaveGate(utxoMetadataService, showsLocks = false)

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating }) {
        isLocked.shouldBeTrue()
      }

      service.gate.complete(Unit)
      awaitUntilBody<CoinDetailBodyModel>(matching = { !it.isLockUpdating }) {
        // Keeps the saved lock for a moment, in case the list is about to show it.
        isLocked.shouldBeTrue()
      }
      // Then follows the coin, which a sync changed back.
      awaitUntilBody<CoinDetailBodyModel>(matching = { !it.isLocked })
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a saved lock stays on while the coin list catches up, rather than flicking back") {
    val service = SaveGate(utxoMetadataService, showsLocks = false)

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating })

      service.gate.complete(Unit)
      awaitUntilBody<CoinDetailBodyModel>(matching = { !it.isLockUpdating }) {
        isLocked.shouldBeTrue()
      }
      // The list shows the lock a moment after the save finished, as it does on a device. A label
      // change with it makes the screen show the new list.
      val outPoint = confirmedCoin.outPoint.toWalletUtxoOutPoint()
      utxoMetadataService.setFrozen(setOf(outPoint), true)
      val label = utxoMetadataService.createLabel("Savings").value
      utxoMetadataService.setLabels(outPoint, setOf(label.id))
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.labelNames.isNotEmpty() }) {
        isLocked.shouldBeTrue()
      }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a lock outlives the coin reloading, and leaving from loading waits for it") {
    val service = SaveGate(utxoMetadataService)

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating })
      utxoMetadataService.utxos.value = null
      awaitUntilBody<LoadingSuccessBodyModel> {
        onBack.shouldNotBeNull().invoke()
      }
      onBackCalls.expectNoEvents()

      service.gate.complete(Unit)
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldContainExactly(confirmedCoin.outPoint.toWalletUtxoOutPoint())
  }

  test("the label sheet stays open while its labels save") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.createLabel("Savings")

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected }) {
        clickPrimaryButton()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.isSaving }) {
        onBack()
      }
      // Closing is ignored while the save runs: a new label still shows in the saving sheet.
      utxoMetadataService.createLabel("Spending")
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.size == 2 }) {
        isSaving.shouldBeTrue()
      }

      service.gate.complete(Unit)
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().labelNames.shouldContainExactly("Savings")
      }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a lock that fails while the label sheet is open keeps the sheet's unsaved choice") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.createLabel("Savings")
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating }) {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected })

      service.gate.complete(Unit)
      awaitUntilSheet<FormBodyModel>(id = COIN_DETAIL_UPDATE_ERROR) {
        header?.headline.shouldBe("We couldn't lock this coin")
        clickPrimaryButton()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().isSelected.shouldBeTrue()
        isSaving.shouldBeFalse()
      }
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldBeEmpty()
  }

  test("a sheet that reports closing after an error replaced it leaves the error") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.createLabel("Savings")
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected }) {
        clickPrimaryButton()
      }
      var closeLabels: (() -> Unit)? = null
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = {
          (it.bottomSheetModel?.body as? CoinLabelsSheetBodyModel)?.isSaving == true
        }
      ) {
        closeLabels = bottomSheetModel.shouldNotBeNull().onClosed
      }
      closeLabels.shouldNotBeNull().invoke()
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().onLockedChange(false)
      }
      var closeUnlock: (() -> Unit)? = null
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel?.body is CoinUnlockSheetBodyModel }
      ) {
        closeUnlock = bottomSheetModel.shouldNotBeNull().onClosed
      }

      // The labels fail while the unlock sheet hides, and it reports closing afterward.
      service.gate.complete(Unit)
      var closeError: (() -> Unit)? = null
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = {
          (it.bottomSheetModel?.body as? FormBodyModel)?.id == COIN_DETAIL_UPDATE_ERROR
        }
      ) {
        closeError = bottomSheetModel.shouldNotBeNull().onClosed
      }
      closeUnlock.shouldNotBeNull().invoke()

      // A new tip makes the screen update, and the error is still there.
      bitcoinBlockchain.latestBlockHeight = Ok(CHAIN_TIP_HEIGHT + 1)
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingBody = { it.confirmationsText == "7 confirmations" }
      ) {
        (bottomSheetModel?.body as? FormBodyModel)?.id.shouldBe(COIN_DETAIL_UPDATE_ERROR)
      }

      // The error's own close still clears it.
      closeError.shouldNotBeNull().invoke()
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      )
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a lock and labels that both fail show one error for both") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.createLabel("Savings")
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating }) {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected }) {
        clickPrimaryButton()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.isSaving })

      service.gate.complete(Unit)
      awaitUntilSheet<FormBodyModel>(
        id = COIN_DETAIL_UPDATE_ERROR,
        matching = { it.header?.headline == "We couldn't save your changes to this coin" }
      ) {
        clickPrimaryButton()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().isSelected.shouldBeTrue()
        isSaving.shouldBeFalse()
      }
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldBeEmpty()
    labelNamesOf(confirmedCoin).shouldBeEmpty()
  }

  test("swiping away a lock error keeps the label sheet's choice for Manage") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.createLabel("Savings")
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating }) {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected })

      service.gate.complete(Unit)
      var closeError: (() -> Unit)? = null
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = {
          (it.bottomSheetModel?.body as? FormBodyModel)?.id == COIN_DETAIL_UPDATE_ERROR
        }
      ) {
        closeError = bottomSheetModel.shouldNotBeNull().onClosed
      }
      // A swipe hides the error before it reports closing, so the label sheet doesn't pop back.
      closeError.shouldNotBeNull().invoke()
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().isSelected.shouldBeTrue()
        isSaving.shouldBeFalse()
      }
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldBeEmpty()
  }

  test("a set-aside label choice outlasts a later lock error that's swiped away") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.createLabel("Savings")
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    suspend fun ReceiveTurbine<ScreenModel>.swipeAwayError() {
      var closeError: (() -> Unit)? = null
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = {
          (it.bottomSheetModel?.body as? FormBodyModel)?.id == COIN_DETAIL_UPDATE_ERROR
        }
      ) {
        closeError = bottomSheetModel.shouldNotBeNull().onClosed
      }
      closeError.shouldNotBeNull().invoke()
    }

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating }) {
        onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().onToggle()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel>(matching = { it.labels.single().isSelected })

      service.gate.complete(Unit)
      swipeAwayError()
      // The customer tries the lock again before going back to the labels, and it fails too.
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().onLockedChange(true)
      }
      swipeAwayError()
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel == null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().onEditLabels()
      }
      awaitUntilSheet<CoinLabelsSheetBodyModel> {
        labels.single().isSelected.shouldBeTrue()
      }
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldBeEmpty()
  }

  test("the slider stays locked until its own save finishes, even once the list shows it") {
    val service = SaveGate(utxoMetadataService)

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating })
      // The list shows the lock before the save finishes, as when the write lands before the
      // rest of the save does. A label change with it makes the screen show the new list.
      val outPoint = confirmedCoin.outPoint.toWalletUtxoOutPoint()
      utxoMetadataService.setFrozen(setOf(outPoint), true)
      val label = utxoMetadataService.createLabel("Savings").value
      utxoMetadataService.setLabels(outPoint, setOf(label.id))
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.labelNames.isNotEmpty() }) {
        isLockUpdating.shouldBeTrue()
      }

      service.gate.complete(Unit)
      awaitUntilBody<CoinDetailBodyModel>(matching = { !it.isLockUpdating }) {
        isLocked.shouldBeTrue()
      }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("sliding to lock saves the lock, and the slider can't be slid until it's saved") {
    val service = SaveGate(utxoMetadataService)

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        lockSlider().run {
          isLocked.shouldBeFalse()
          isEnabled.shouldBeTrue()
          onLockedChange(true)
        }
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating }) {
        lockSlider().isLocked.shouldBeTrue()
        lockSlider().isEnabled.shouldBeFalse()
      }

      service.gate.complete(Unit)
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLocked && !it.isLockUpdating }) {
        lockSlider().isEnabled.shouldBeTrue()
      }
      cancelAndIgnoreRemainingEvents()
    }

    frozenOutPoints().shouldContainExactly(confirmedCoin.outPoint.toWalletUtxoOutPoint())
  }

  test("a lock that fails after the coin is spent shows the error, then leaves") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating })
      utxoMetadataService.utxos.value = listOf(pendingCoin)
      awaitUntilBody<LoadingSuccessBodyModel>()

      service.gate.complete(Unit)
      awaitUntilSheet<FormBodyModel>(id = COIN_DETAIL_UPDATE_ERROR) {
        header?.headline.shouldBe("We couldn't lock this coin")
        onBackCalls.expectNoEvents()
        clickPrimaryButton()
      }
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a lock that fails after coin control turns off shows the error, then leaves") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating })
      coinControlGate.on.value = false
      awaitUntilBody<LoadingSuccessBodyModel>()

      service.gate.complete(Unit)
      awaitUntilSheet<FormBodyModel>(id = COIN_DETAIL_UPDATE_ERROR) {
        header?.headline.shouldBe("We couldn't lock this coin")
        onBackCalls.expectNoEvents()
        clickPrimaryButton()
      }
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a lock that fails while leaving shows the error and stays on the screen") {
    val service = SaveGate(utxoMetadataService)
    utxoMetadataService.editError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine(service).test(props(confirmedCoin)) {
      awaitLoadedDetail {
        onLockedChange(true)
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLockUpdating }) {
        onBack()
      }
      awaitUntilBody<CoinDetailBodyModel>(matching = { it.isLeaving })

      service.gate.complete(Unit)
      awaitUntilScreenWithBody<CoinDetailBodyModel>(
        matchingScreen = { it.bottomSheetModel != null }
      ) {
        body.shouldBeInstanceOf<CoinDetailBodyModel>().isLeaving.shouldBeFalse()
        bottomSheetModel.shouldNotBeNull().body.shouldBeInstanceOf<FormBodyModel>()
          .header?.headline.shouldBe("We couldn't lock this coin")
      }
      cancelAndIgnoreRemainingEvents()
    }

    onBackCalls.expectNoEvents()
    frozenOutPoints().shouldBeEmpty()
  }

  test("shows an error when the coin can't load") {
    utxoMetadataService.readError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine.test(props(confirmedCoin)) {
      awaitUntilBody<FormBodyModel>(COIN_DETAIL_LOAD_ERROR) {
        clickPrimaryButton()
      }
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("leaves the screen when coin control is off, as with the Settings switch off") {
    coinControlGate.on.value = false

    stateMachine.test(props(confirmedCoin)) {
      awaitUntilBody<LoadingSuccessBodyModel>()
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }
})

private const val CHAIN_TIP_HEIGHT = 1_000L

/**
 * Holds each lock and label save until [gate] completes, as a slow database write would.
 *
 * @property showsLocks whether a lock save shows in the coin list. When it doesn't, the save
 * succeeds but the coin keeps its old value, as if a sync changed it back first.
 */
private class SaveGate(
  private val delegate: UtxoMetadataServiceFake,
  private val showsLocks: Boolean = true,
) : UtxoMetadataService by delegate {
  val gate = CompletableDeferred<Unit>()

  override suspend fun setFrozen(
    outPoints: Set<WalletUtxoOutPoint>,
    isFrozen: Boolean,
  ): Result<Unit, UtxoMetadataServiceError> {
    gate.await()
    if (!showsLocks) return Ok(Unit)
    return delegate.setFrozen(outPoints, isFrozen)
  }

  override suspend fun setLabels(
    outPoint: WalletUtxoOutPoint,
    labelIds: Set<UtxoLabelId>,
  ): Result<Unit, UtxoMetadataServiceError> {
    gate.await()
    return delegate.setLabels(outPoint, labelIds)
  }
}

private val confirmedTransaction = BitcoinTransactionReceive.copy(
  id = "c".repeat(64),
  confirmationStatus = Confirmed(
    blockTime = BlockTime(height = 995, timestamp = Instant.fromEpochSeconds(100))
  )
)

private val confirmedCoin = utxo(txid = confirmedTransaction.id, sats = 30_000u)
private val pendingCoin = utxo(txid = BitcoinTransactionFake.id, sats = 50_000u)

private val TX_PREFIX = BitcoinTransactionFake.id.take(4)
private val TX_SUFFIX = BitcoinTransactionFake.id.takeLast(4)

private val ADDRESS = BitcoinAddress("bc1q${"0".repeat(36)}cc00")

/**
 * Waits for the detail screen once the chain tip has loaded, so no later emission is left
 * unconsumed.
 */
private suspend fun ReceiveTurbine<ScreenModel>.awaitLoadedDetail(
  validate: CoinDetailBodyModel.() -> Unit = {},
): CoinDetailBodyModel =
  awaitUntilBody<CoinDetailBodyModel>(
    matching = { it.confirmationsText != null },
    validate = validate
  )

private fun CoinDetailBodyModel.lockSwitchOrNull() =
  mainContentList.filterIsInstance<FormMainContentModel.ListGroup>()
    .flatMap { it.listGroupModel.items }
    .mapNotNull { (it.trailingAccessory as? ListItemAccessory.SwitchAccessory)?.model }
    .singleOrNull()

private fun CoinDetailBodyModel.lockSwitch() = lockSwitchOrNull().shouldNotBeNull()

private fun CoinDetailBodyModel.lockSlider(): CoinLockSliderModel =
  preFooterContentList.filterIsInstance<FormMainContentModel.CustomContent>()
    .map { it.item }
    .filterIsInstance<CoinLockSliderModel>()
    .single()

/** Waits for the unlock sheet, and checks the slider waits at the unlocked end behind it. */
private suspend fun ReceiveTurbine<ScreenModel>.awaitUnlockSheet(): CoinUnlockSheetBodyModel {
  val screen = awaitUntilScreenWithBody<CoinDetailBodyModel>(
    matchingScreen = { it.bottomSheetModel?.body is CoinUnlockSheetBodyModel }
  ) {
    body.shouldBeInstanceOf<CoinDetailBodyModel>().run {
      isConfirmingUnlock.shouldBeTrue()
      lockSlider().isConfirmingUnlock.shouldBeTrue()
    }
  }
  return screen.bottomSheetModel.shouldNotBeNull().body.shouldBeInstanceOf<CoinUnlockSheetBodyModel>()
    .apply {
      header?.headline.shouldBe("Unlock UTXO")
      primaryButton?.text.shouldBe("Unlock")
    }
}

private fun utxo(
  txid: String,
  sats: ULong,
) = BdkUtxo(
  outPoint = BdkOutPoint(txid = txid, vout = 0u),
  txOut = BdkTxOut(
    value = sats,
    scriptPubkey = BdkScriptMock(
      rawOutputScript = "$txid:0".encodeToByteArray().map { it.toUByte() }
    )
  ),
  isSpent = false
)
