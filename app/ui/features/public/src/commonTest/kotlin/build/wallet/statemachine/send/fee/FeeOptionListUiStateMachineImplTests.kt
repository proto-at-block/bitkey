package build.wallet.statemachine.send.fee

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.*
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.compose.collections.immutableListOf
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.setFlagValue
import build.wallet.money.BitcoinMoney
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryMock
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.statemachine.core.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.persistentMapOf

class FeeOptionListUiStateMachineImplTests : FunSpec({
  val feeOptionUiStateMachine = FeeOptionUiStateMachineMock()
  val fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryMock(turbines::create)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val frozenOutPointsReader = FrozenOutPointsReaderFake()
  val coinControlFeatureFlag = CoinControlFeatureFlag(FeatureFlagDaoFake())

  val stateMachine = FeeOptionListUiStateMachineImpl(
    feeOptionUiStateMachine = feeOptionUiStateMachine,
    fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
    bitcoinWalletService = bitcoinWalletService,
    frozenOutPointsReader = frozenOutPointsReader,
    coinControlFeatureFlag = coinControlFeatureFlag
  )

  // Uses the real fee option state machine, so tests can check which options are enabled.
  val stateMachineWithRealFeeOptions = FeeOptionListUiStateMachineImpl(
    feeOptionUiStateMachine = FeeOptionUiStateMachineImpl(
      currencyConverter = CurrencyConverterFake(),
      moneyDisplayFormatter = MoneyDisplayFormatterFake
    ),
    fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
    bitcoinWalletService = bitcoinWalletService,
    frozenOutPointsReader = frozenOutPointsReader,
    coinControlFeatureFlag = coinControlFeatureFlag
  )

  val props = FeeOptionListProps(
    transactionBaseAmount = BitcoinMoney.btc(1.0),
    fees = persistentMapOf(
      FASTEST to Fee(BitcoinMoney.btc(10.0)),
      THIRTY_MINUTES to Fee(BitcoinMoney.btc(2.0)),
      SIXTY_MINUTES to Fee(BitcoinMoney.btc(1.0))
    ),
    defaultPriority = THIRTY_MINUTES,
    exchangeRates = immutableListOf(),
    onOptionSelected = {}
  )

  val selectedUtxo = BdkUtxo(
    outPoint = BdkOutPoint("selected", 0u),
    txOut = BdkTxOut(value = 30_000u, scriptPubkey = BdkScriptMock()),
    isSpent = false
  )
  // Sending 20,000 sats: 100,000 sats pays for every fee, 30,000 pays for all but the first.
  val propsWithSmallFees = props.copy(
    transactionBaseAmount = BitcoinMoney.sats(20_000),
    fees = persistentMapOf(
      FASTEST to Fee(BitcoinMoney.sats(15_000)),
      THIRTY_MINUTES to Fee(BitcoinMoney.sats(5_000)),
      SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
    )
  )

  val otherUtxo = BdkUtxo(
    outPoint = BdkOutPoint("other", 0u),
    txOut = BdkTxOut(value = 70_000u, scriptPubkey = BdkScriptMock()),
    isSpent = false
  )

  beforeTest {
    bitcoinWalletService.reset()
    frozenOutPointsReader.reset()
    coinControlFeatureFlag.reset()
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.sats(100_000)),
      utxos = Utxos(confirmed = setOf(selectedUtxo, otherUtxo), unconfirmed = emptySet())
    )
  }

  test("list is created with all fees") {
    stateMachine.test(props = props) {
      awaitItem().apply {
        options.size.shouldBe(3)
        options[1].selected.shouldBeTrue()
      }
    }
  }

  test("options are checked against the wallet balance without a selection") {
    stateMachine.test(props = props) {
      awaitItem()
      feeOptionUiStateMachine.latestProps.shouldNotBeNull()
        .spendableAmount.shouldBe(BitcoinMoney.sats(100_000))
    }
  }

  test("options are checked against the selected UTXOs' total with a selection") {
    stateMachine.test(props = props.copy(selectedOutPoints = setOf(selectedUtxo.outPoint))) {
      awaitItem()
      feeOptionUiStateMachine.latestProps.shouldNotBeNull()
        .spendableAmount.shouldBe(BitcoinMoney.sats(30_000))
    }
  }

  test("without a selection, an option only locked coins could pay for is disabled") {
    // 30,000 sats are unlocked, which doesn't pay for the 15,000 sat fee, though the full 100,000
    // sat balance would.
    coinControlFeatureFlag.setFlagValue(true)
    frozenOutPointsReader.freeze(otherUtxo.outPoint)

    stateMachineWithRealFeeOptions.test(props = propsWithSmallFees) {
      awaitUntil { it.options[1].enabled }.apply {
        options[0].enabled.shouldBeFalse()
        options[2].enabled.shouldBeTrue()
      }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("with coin control on, every option is disabled until locked coins are read") {
    coinControlFeatureFlag.setFlagValue(true)
    frozenOutPointsReader.freeze()

    stateMachineWithRealFeeOptions.test(props = propsWithSmallFees) {
      // The first model is built before the locks are read.
      awaitItem().options.forEach {
        it.enabled.shouldBeFalse()
        it.selected.shouldBeFalse()
      }

      awaitUntil { list -> list.options.all { it.enabled } }.apply {
        options[1].selected.shouldBeTrue()
        // Options enabled by the read can be tapped.
        options[0].onClick.shouldNotBeNull().invoke()
      }

      awaitUntil { it.options[0].selected }
      cancelAndIgnoreRemainingEvents()
    }
  }

  test("a selection is checked against its own total even with coins locked") {
    coinControlFeatureFlag.setFlagValue(true)
    frozenOutPointsReader.freeze(otherUtxo.outPoint)

    stateMachine.test(props = props.copy(selectedOutPoints = setOf(selectedUtxo.outPoint))) {
      awaitItem()
      feeOptionUiStateMachine.latestProps.shouldNotBeNull()
        .spendableAmount.shouldBe(BitcoinMoney.sats(30_000))
      cancelAndIgnoreRemainingEvents()
    }
  }
})
