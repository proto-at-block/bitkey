package build.wallet.statemachine.coincontrol.list

import app.cash.turbine.plusAssign
import bitkey.account.AccountConfigServiceFake
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.BlockTime
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.OutputAddressDecoderFake
import build.wallet.bitcoin.metadata.CoinControlGateFake
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.metadata.UtxoMetadataServiceFake
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.bitcoin.transactions.BitcoinTransactionFake
import build.wallet.bitcoin.transactions.BitcoinTransactionReceive
import build.wallet.coroutines.turbine.turbines
import build.wallet.money.currency.USD
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryFake
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.exchange.ExchangeRateServiceFake
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.coincontrol.CoinRowModel
import build.wallet.statemachine.coincontrol.detail.CoinDetailUiProps
import build.wallet.statemachine.coincontrol.detail.CoinDetailUiStateMachine
import build.wallet.statemachine.coincontrol.list.CoinListEventTrackerScreenId.COIN_LIST_LOAD_ERROR
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitUntilBody
import build.wallet.statemachine.ui.awaitUntilBodyMock
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.time.DateTimeFormatterMock
import build.wallet.time.TimeZoneProviderMock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.Instant

class CoinListUiStateMachineImplTests : FunSpec({
  val utxoMetadataService = UtxoMetadataServiceFake()
  val coinControlGate = CoinControlGateFake()
  val outputAddressDecoder = OutputAddressDecoderFake()
  val currencyConverter = CurrencyConverterFake()
  val stateMachine = CoinListUiStateMachineImpl(
    utxoMetadataService = utxoMetadataService,
    coinControlGate = coinControlGate,
    moneyDisplayFormatter = MoneyDisplayFormatterFake,
    dateTimeFormatter = DateTimeFormatterMock(),
    timeZoneProvider = TimeZoneProviderMock(),
    accountConfigService = AccountConfigServiceFake(),
    outputAddressDecoder = outputAddressDecoder,
    exchangeRateService = ExchangeRateServiceFake(),
    fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryFake(USD),
    currencyConverter = currencyConverter,
    coinDetailUiStateMachine = object : CoinDetailUiStateMachine,
      ScreenStateMachineMock<CoinDetailUiProps>("coin-detail") {}
  )

  val onBackCalls = turbines.create<Unit>("on back calls")
  val props = CoinListUiProps(onBack = { onBackCalls += Unit })

  beforeTest {
    utxoMetadataService.reset()
    outputAddressDecoder.reset()
    currencyConverter.reset()
    currencyConverter.conversionRate = 100_000.0
    outputAddressDecoder.addresses[newer.txOut.scriptPubkey.rawOutputScript] = ADDRESS
    coinControlGate.reset()
    utxoMetadataService.utxos.value = listOf(older, newer, pending, locked)
    utxoMetadataService.transactions.value =
      listOf(olderTransaction, newerTransaction, BitcoinTransactionFake)
    utxoMetadataService.setFrozen(setOf(locked.outPoint.toWalletUtxoOutPoint()), isFrozen = true)
  }

  test("shows a loading screen until the coins load") {
    utxoMetadataService.utxos.value = null

    stateMachine.test(props) {
      awaitBody<LoadingSuccessBodyModel>()
    }
  }

  test("the Available tab lists unlocked coins, pending first, then newest first") {
    stateMachine.test(props) {
      awaitUntilBody<CoinListBodyModel> {
        selectedTab.shouldBe(CoinListTab.Available)
        coins.map { it.id }.shouldContainExactly(pending.id, newer.id, older.id)
        coins.none { it.isFrozen }.shouldBeTrue()
        // Rows have no selection and open details on tap.
        coins.all { it.selection == null && it.onClick != null }.shouldBeTrue()
        coin(newer).titleText.shouldBe(ADDRESS.truncatedAddress())
        coin(newer).amountText.shouldBe("$20.00")
        coin(newer).secondaryAmountText.shouldBe("₿20,000")
        coin(pending).detailText.shouldBe("Pending")
      }
    }
  }

  test("a confirmed coin without its transaction is listed last") {
    val undated = utxo(txid = "c".repeat(64), vout = 0u, sats = 10_000u)
      .copy(confirmationHeight = 999)
    utxoMetadataService.utxos.value = listOf(older, newer, pending, locked, undated)

    stateMachine.test(props) {
      awaitUntilBody<CoinListBodyModel>(matching = { it.coins.size == 4 }) {
        coins.map { it.id }.shouldContainExactly(pending.id, newer.id, older.id, undated.id)
        coin(undated).detailText.shouldBe("Confirmed")
      }
    }
  }

  test("the Locked tab lists locked coins") {
    stateMachine.test(props) {
      awaitUntilBody<CoinListBodyModel> {
        onSelectTab(CoinListTab.Locked)
      }
      awaitUntilBody<CoinListBodyModel>(matching = { it.selectedTab == CoinListTab.Locked }) {
        coins.map { it.id }.shouldContainExactly(locked.id)
        coin(locked).isFrozen.shouldBeTrue()
      }
    }
  }

  test("opens on the tab it's given") {
    stateMachine.test(props.copy(initialTab = CoinListTab.Locked)) {
      awaitUntilBody<CoinListBodyModel> {
        selectedTab.shouldBe(CoinListTab.Locked)
        coins.map { it.id }.shouldContainExactly(locked.id)
      }
    }
  }

  test("a tab without coins is empty") {
    utxoMetadataService.setFrozen(setOf(locked.outPoint.toWalletUtxoOutPoint()), isFrozen = false)

    stateMachine.test(props.copy(initialTab = CoinListTab.Locked)) {
      awaitUntilBody<CoinListBodyModel> {
        coins.shouldBeEmpty()
      }
    }
  }

  test("tapping a coin opens its details, and back returns to the same tab") {
    stateMachine.test(props.copy(initialTab = CoinListTab.Locked)) {
      awaitUntilBody<CoinListBodyModel> {
        coin(locked).onClick.shouldNotBeNull().invoke()
      }
      awaitUntilBodyMock<CoinDetailUiProps>("coin-detail") {
        outPoint.shouldBe(locked.outPoint.toWalletUtxoOutPoint())
        // Label management isn't linked from here yet.
        onManageLabels.shouldBeNull()
        onBack()
      }
      awaitUntilBody<CoinListBodyModel> {
        selectedTab.shouldBe(CoinListTab.Locked)
      }
    }
  }

  test("a coin locked from its details moves to the Locked tab") {
    stateMachine.test(props) {
      awaitUntilBody<CoinListBodyModel> {
        coin(newer).onClick.shouldNotBeNull().invoke()
      }
      val detailProps = awaitUntilBodyMock<CoinDetailUiProps>("coin-detail") {}

      utxoMetadataService.setFrozen(setOf(detailProps.outPoint), isFrozen = true)
      detailProps.onBack()

      awaitUntilBody<CoinListBodyModel>(matching = { it.coins.none { coin -> coin.id == newer.id } }) {
        coins.map { it.id }.shouldContainExactly(pending.id, older.id)
        onSelectTab(CoinListTab.Locked)
      }
      awaitUntilBody<CoinListBodyModel>(matching = { it.selectedTab == CoinListTab.Locked }) {
        coins.map { it.id }.shouldContainExactly(newer.id, locked.id)
      }
    }
  }

  test("a coin unlocked from its details moves to the Available tab") {
    stateMachine.test(props.copy(initialTab = CoinListTab.Locked)) {
      awaitUntilBody<CoinListBodyModel> {
        coin(locked).onClick.shouldNotBeNull().invoke()
      }
      val detailProps = awaitUntilBodyMock<CoinDetailUiProps>("coin-detail") {}

      utxoMetadataService.setFrozen(setOf(detailProps.outPoint), isFrozen = false)
      detailProps.onBack()

      awaitUntilBody<CoinListBodyModel>(matching = { it.coins.isEmpty() }) {
        onSelectTab(CoinListTab.Available)
      }
      awaitUntilBody<CoinListBodyModel>(matching = { it.selectedTab == CoinListTab.Available }) {
        coins.map { it.id }.shouldContainExactly(pending.id, newer.id, older.id, locked.id)
        coin(locked).isFrozen.shouldBeFalse()
      }
    }
  }

  test("coins that can't be loaded show an error that goes back") {
    utxoMetadataService.readError = UtxoMetadataServiceError.NoActiveAccount

    stateMachine.test(props) {
      awaitUntilBody<FormBodyModel>(matching = { it.id == COIN_LIST_LOAD_ERROR }) {
        clickPrimaryButton()
      }
    }

    onBackCalls.awaitItem()
  }

  test("open details stay open when coin control is disabled, and the list leaves after them") {
    stateMachine.test(props) {
      awaitUntilBody<CoinListBodyModel> {
        coin(newer).onClick.shouldNotBeNull().invoke()
      }
      val detailProps = awaitUntilBodyMock<CoinDetailUiProps>("coin-detail") {}

      // Details wait for any save before they close, so the list keeps showing them until they
      // go back.
      coinControlGate.on.value = false
      onBackCalls.expectNoEvents()

      detailProps.onBack()
      awaitUntilBody<LoadingSuccessBodyModel>()
      onBackCalls.awaitItem()
    }
  }

  test("leaves the screen when coin control is off, as with the Settings switch off") {
    coinControlGate.on.value = false

    stateMachine.test(props) {
      awaitUntilBody<LoadingSuccessBodyModel>()
      // Leaving runs from an effect, so it's awaited while the screen is still composed.
      onBackCalls.awaitItem()
      cancelAndIgnoreRemainingEvents()
    }
  }
})

private val olderTransaction = BitcoinTransactionReceive.copy(
  id = "a".repeat(64),
  confirmationStatus = Confirmed(
    blockTime = BlockTime(height = 990, timestamp = Instant.fromEpochSeconds(100))
  )
)
private val newerTransaction = BitcoinTransactionReceive.copy(
  id = "b".repeat(64),
  confirmationStatus = Confirmed(
    blockTime = BlockTime(height = 995, timestamp = Instant.fromEpochSeconds(200))
  )
)

private val older = utxo(txid = olderTransaction.id, vout = 0u, sats = 30_000u)
private val locked = utxo(txid = olderTransaction.id, vout = 1u, sats = 40_000u)
private val newer = utxo(txid = newerTransaction.id, vout = 0u, sats = 20_000u)
private val pending = utxo(txid = BitcoinTransactionFake.id, vout = 0u, sats = 50_000u)

private val ADDRESS = BitcoinAddress("bc1q${"0".repeat(36)}bb00")

private val BdkUtxo.id: String get() = "${outPoint.txid}:${outPoint.vout}"

private fun CoinListBodyModel.coin(utxo: BdkUtxo): CoinRowModel = coins.single { it.id == utxo.id }

private fun utxo(
  txid: String,
  vout: UInt,
  sats: ULong,
) = BdkUtxo(
  outPoint = BdkOutPoint(txid = txid, vout = vout),
  txOut = BdkTxOut(
    value = sats,
    scriptPubkey = BdkScriptMock(
      rawOutputScript = "$txid:$vout".encodeToByteArray().map { it.toUByte() }
    )
  ),
  isSpent = false
)
