package build.wallet.bitcoin.utxo

import build.wallet.account.AccountServiceFake
import build.wallet.account.AccountStatus.ActiveAccount
import build.wallet.bdk.bindings.BdkUtxoMock
import build.wallet.bdk.bindings.BdkUtxoMock2
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.address.BitcoinAddressServiceFake
import build.wallet.bitcoin.blockchain.BitcoinBlockchainMock
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.utxo.UtxoConsolidationType.ConsolidateAll
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod.DrainAllFromUtxos
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue
import build.wallet.feature.flags.UtxoMaxConsolidationCountFeatureFlag
import build.wallet.money.BitcoinMoney.Companion.sats
import build.wallet.bdk.bindings.someBdkError
import build.wallet.db.DbQueryError
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class UtxoConsolidationServiceImplTests : FunSpec({
  val accountService = AccountServiceFake()
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val bitcoinAddressService = BitcoinAddressServiceFake()
  val bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock()
  val bitcoinBlockchain = BitcoinBlockchainMock(turbines::create)
  val spendingWallet = SpendingWalletMock(turbines::create)
  val utxoMaxConsolidationCountFeatureFlag = UtxoMaxConsolidationCountFeatureFlag(FeatureFlagDaoFake())
  val frozenOutPointsReader = FrozenOutPointsReaderFake()

  val utxoConsolidationService = UtxoConsolidationServiceImpl(
    accountService = accountService,
    bitcoinWalletService = bitcoinWalletService,
    bitcoinAddressService = bitcoinAddressService,
    bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
    bitcoinBlockchain = bitcoinBlockchain,
    utxoMaxConsolidationCountFeatureFlag = utxoMaxConsolidationCountFeatureFlag,
    frozenOutPointsReader = frozenOutPointsReader
  )

  beforeTest {
    accountService.reset()
    bitcoinWalletService.reset()
    bitcoinAddressService.reset()
    bitcoinBlockchain.reset()
    spendingWallet.reset()
    utxoMaxConsolidationCountFeatureFlag.reset()
    frozenOutPointsReader.reset()

    utxoMaxConsolidationCountFeatureFlag.setFlagValue(FeatureFlagValue.DoubleFlag(150.0))
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      utxos = Utxos(
        confirmed = setOf(
          BdkUtxoMock,
          BdkUtxoMock2
        ),
        unconfirmed = setOf()
      )
    )
    bitcoinWalletService.spendingWallet.value = spendingWallet
  }

  test("prepareUtxoConsolidation happy path") {
    val consolidationParams = utxoConsolidationService.prepareUtxoConsolidation().value.single()
    consolidationParams.should {
      it.type.shouldBe(ConsolidateAll)
      it.balance.shouldBe(sats(3L))
      it.eligibleUtxoCount.shouldBe(2)
      it.consolidationCost.isPositive.shouldBeTrue()
      it.walletHasUnconfirmedUtxos.shouldBeFalse()
      it.walletExceedsMaxUtxoCount.shouldBeFalse()
      it.maxUtxoCount.shouldBe(150)
    }
  }

  test("utxos above maximum amount") {
    // A set of 200 UTXOs, each with a value of 2.
    val confirmedUtxos = List(200) {
      BdkUtxoMock2.copy(
        outPoint = BdkUtxoMock2.outPoint.copy(
          txid = it.toString()
        )
      )
    }.toSet()

    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      utxos = Utxos(
        confirmed = confirmedUtxos + setOf(BdkUtxoMock), // Adds a UTXO with value of 1
        unconfirmed = setOf(BdkUtxoMock2)
      )
    )

    val consolidationParams = utxoConsolidationService.prepareUtxoConsolidation().value.single()
    consolidationParams.should {
      it.type.shouldBe(ConsolidateAll)
      it.balance.shouldBe(sats(299L))
      it.eligibleUtxoCount.shouldBe(150)
      it.consolidationCost.isPositive.shouldBeTrue()
      it.walletHasUnconfirmedUtxos.shouldBeTrue()
      it.walletExceedsMaxUtxoCount.shouldBeTrue()
      it.maxUtxoCount.shouldBe(150)
    }
  }

  test("utxo max == 0 does not filter") {
    utxoMaxConsolidationCountFeatureFlag.setFlagValue(FeatureFlagValue.DoubleFlag(0.0))
    val consolidationParams = utxoConsolidationService.prepareUtxoConsolidation().value.single()
    consolidationParams.should {
      it.type.shouldBe(ConsolidateAll)
      it.balance.shouldBe(sats(3L))
      it.eligibleUtxoCount.shouldBe(2)
      it.consolidationCost.isPositive.shouldBeTrue()
      it.walletHasUnconfirmedUtxos.shouldBeFalse()
      it.walletExceedsMaxUtxoCount.shouldBeFalse()
      it.maxUtxoCount.shouldBe(0)
    }
  }

  test("no confirmed utxos") {
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      utxos = Utxos(
        confirmed = setOf(),
        unconfirmed = setOf(
          BdkUtxoMock,
          BdkUtxoMock2
        )
      )
    )

    val consolidationParams = utxoConsolidationService.prepareUtxoConsolidation()
    consolidationParams.shouldBeErr(NotEnoughUtxosToConsolidateError(utxoCount = 0))
  }

  // BdkUtxoMock and BdkUtxoMock2 share an outpoint, so these tests give each UTXO its own.
  fun utxo(
    txid: String,
    value: ULong,
  ) = BdkUtxoMock.copy(
    outPoint = BdkUtxoMock.outPoint.copy(txid = txid),
    txOut = BdkUtxoMock.txOut.copy(value = value)
  )

  test("frozen utxos are left out of the consolidation") {
    val frozen = utxo("frozen", 100u)
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      utxos = Utxos(
        confirmed = setOf(utxo("a", 1u), utxo("b", 2u), frozen),
        unconfirmed = setOf()
      )
    )
    frozenOutPointsReader.freeze(frozen.outPoint)

    val consolidationParams = utxoConsolidationService.prepareUtxoConsolidation().value.single()

    consolidationParams.eligibleUtxoCount.shouldBe(2)
    consolidationParams.balance.shouldBe(sats(3L))
  }

  test("not enough utxos to consolidate once frozen ones are left out") {
    val frozen = utxo("frozen", 100u)
    bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
      utxos = Utxos(confirmed = setOf(utxo("a", 1u), frozen), unconfirmed = setOf())
    )
    frozenOutPointsReader.freeze(frozen.outPoint)

    utxoConsolidationService.prepareUtxoConsolidation()
      .shouldBeErr(NotEnoughUtxosToConsolidateError(utxoCount = 1))
  }

  test("consolidation fails when freeze states can't be read") {
    frozenOutPointsReader.result = Err(DbQueryError(cause = RuntimeException("db")))

    utxoConsolidationService.prepareUtxoConsolidation().shouldBeErrOfType<DbQueryError>()
  }

  test("standard consolidation doesn't ask the wallet to include frozen utxos") {
    utxoConsolidationService.prepareUtxoConsolidation().value.single()

    spendingWallet.lastCreateSignedPsbtConstructionType
      .shouldBeInstanceOf<PsbtConstructionMethod.DrainAllFromUtxos>()
      .includeFrozen.shouldBeFalse()
  }

  listOf(UtxoConsolidationContext.PrivateWalletMigration, UtxoConsolidationContext.W3Upgrade)
    .forEach { context ->
      test("$context consolidation includes frozen utxos") {
        val frozen = utxo("frozen", 100u)
        bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
          utxos = Utxos(confirmed = setOf(utxo("a", 1u), frozen), unconfirmed = setOf())
        )
        frozenOutPointsReader.freeze(frozen.outPoint)

        val consolidationParams = utxoConsolidationService.prepareUtxoConsolidation(context).value.single()

        consolidationParams.eligibleUtxoCount.shouldBe(2)
        consolidationParams.balance.shouldBe(sats(101L))
        val drain = spendingWallet.lastCreateSignedPsbtConstructionType
          .shouldBeInstanceOf<PsbtConstructionMethod.DrainAllFromUtxos>()
        drain.includeFrozen.shouldBeTrue()
        drain.utxos.shouldBe(setOf(utxo("a", 1u), frozen))
      }

      test("$context consolidation doesn't need freeze states") {
        frozenOutPointsReader.result = Err(DbQueryError(cause = RuntimeException("db")))

        utxoConsolidationService.prepareUtxoConsolidation(context).value.single()
          .eligibleUtxoCount.shouldBe(2)
      }
    }

  context("coinbase outputs") {
    val coinbaseHeight = 800L
    val immatureCoinbase = BdkUtxoMock.copy(
      outPoint = BdkOutPoint(txid = "immature-coinbase", vout = 0u),
      isCoinbase = true,
      confirmationHeight = coinbaseHeight
    )

    fun setConfirmedUtxos(vararg utxos: BdkUtxo) {
      bitcoinWalletService.transactionsData.value = TransactionsDataMock.copy(
        utxos = Utxos(confirmed = utxos.toSet(), unconfirmed = setOf())
      )
    }

    test("excludes immature coinbase outputs") {
      bitcoinBlockchain.latestBlockHeight = Ok(coinbaseHeight + 98)
      setConfirmedUtxos(BdkUtxoMock, BdkUtxoMock2, immatureCoinbase)

      val consolidationParams = utxoConsolidationService.prepareUtxoConsolidation().value.single()

      consolidationParams.eligibleUtxoCount.shouldBe(2)
      consolidationParams.balance.shouldBe(sats(3L))
      spendingWallet.lastCreateSignedPsbtConstructionType
        .shouldBeInstanceOf<DrainAllFromUtxos>()
        .utxos.shouldBe(setOf(BdkUtxoMock, BdkUtxoMock2))
    }

    test("includes coinbase outputs that reached maturity") {
      bitcoinBlockchain.latestBlockHeight = Ok(coinbaseHeight + 99)
      setConfirmedUtxos(BdkUtxoMock, immatureCoinbase)

      val consolidationParams = utxoConsolidationService.prepareUtxoConsolidation().value.single()

      consolidationParams.eligibleUtxoCount.shouldBe(2)
      consolidationParams.balance.shouldBe(sats(2L))
    }

    test("not enough utxos once immature coinbase outputs are excluded") {
      bitcoinBlockchain.latestBlockHeight = Ok(coinbaseHeight + 98)
      setConfirmedUtxos(BdkUtxoMock, immatureCoinbase)

      utxoConsolidationService.prepareUtxoConsolidation()
        .shouldBeErr(NotEnoughUtxosToConsolidateError(utxoCount = 1))
    }

    test("fails when the chain tip is unavailable and the wallet has coinbase outputs") {
      bitcoinBlockchain.latestBlockHeight = Err(someBdkError)
      setConfirmedUtxos(BdkUtxoMock, BdkUtxoMock2, immatureCoinbase)

      utxoConsolidationService.prepareUtxoConsolidation()
        .shouldBeErr(someBdkError)
    }

    test("does not need the chain tip when the wallet has no coinbase outputs") {
      bitcoinBlockchain.latestBlockHeight = Err(someBdkError)

      utxoConsolidationService.prepareUtxoConsolidation().value.single()
        .eligibleUtxoCount.shouldBe(2)
    }
  }
})
