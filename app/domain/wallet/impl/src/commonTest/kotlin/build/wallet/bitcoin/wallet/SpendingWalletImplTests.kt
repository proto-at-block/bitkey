@file:OptIn(DelicateCoroutinesApi::class)

package build.wallet.bitcoin.wallet

import app.cash.turbine.test
import build.wallet.bdk.bindings.BdkAddressBuilderMock
import build.wallet.bdk.bindings.BdkBlockTime
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkOutPointMock
import build.wallet.bdk.bindings.BdkPartiallySignedTransactionBuilderMock
import build.wallet.bdk.bindings.BdkResult
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTransactionDetails
import build.wallet.bdk.bindings.BdkTransactionMock
import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bdk.bindings.BdkTxOutMock
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bdk.bindings.someBdkError
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.bdk.*
import build.wallet.bitcoin.blockchain.BitcoinBlockchainMock
import build.wallet.bitcoin.descriptor.BitcoinDescriptor
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.FeeBumpAllowShrinkingCheckerFake
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod.*
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.awaitNoEvents
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.flags.SpeedUpVerificationFeatureFlag
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.testing.shouldBeErrOfType
import build.wallet.toUByteList
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.ionspin.kotlin.bignum.integer.BigInteger
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okio.ByteString.Companion.encodeUtf8
import kotlin.time.Duration.Companion.milliseconds

class SpendingWalletImplTests : FunSpec({

  val bdkWallet = BdkWalletMock(turbines::create)
  val bdkWalletSyncer = BdkWalletSyncerMock(turbines::create)
  val bdkAddressBuilder = BdkAddressBuilderMock(turbines::create)
  val appSessionManager = AppSessionManagerFake()
  val bitcoinFeeRateEstimator = BitcoinFeeRateEstimatorMock()
  val bdkBumpFeeTxBuilder = BdkBumpFeeTxBuilderMock()
  val feeBumpAllowShrinkingChecker = FeeBumpAllowShrinkingCheckerFake()
  val bitcoinBlockchain = BitcoinBlockchainMock(turbines::create)
  val syncFrequency = 100.milliseconds

  fun buildWallet(syncScope: CoroutineScope) =
    SpendingWalletImpl(
      identifier = "wallet-identifier",
      bdkWallet = bdkWallet,
      networkType = BitcoinNetworkType.BITCOIN,
      bdkTransactionMapper = BdkTransactionMapperMock(),
      bdkWalletSyncer = bdkWalletSyncer,
      bdkPsbtBuilder = BdkPartiallySignedTransactionBuilderMock(),
      bdkTxBuilderFactory = BdkTxBuilderFactoryMock(BdkTxBuilderMock()),
      bdkAddressBuilder = bdkAddressBuilder,
      bdkBumpFeeTxBuilderFactory = BdkBumpFeeTxBuilderFactoryMock(bdkBumpFeeTxBuilder),
      appSessionManager = appSessionManager,
      syncContext = syncScope.coroutineContext,
      bitcoinFeeRateEstimator = bitcoinFeeRateEstimator,
      bitcoinBlockchain = bitcoinBlockchain,
      feeBumpAllowShrinkingChecker = feeBumpAllowShrinkingChecker,
      walletDescriptor = WatchingWalletDescriptor(
        identifier = "spending-wallet-test",
        networkType = BitcoinNetworkType.SIGNET,
        receivingDescriptor = BitcoinDescriptor.Watching("receive"),
        changeDescriptor = BitcoinDescriptor.Watching("change")
      ),
      feeBumpVerifier = FeeBumpVerifierFake(),
      speedUpVerificationFeatureFlag = SpeedUpVerificationFeatureFlag(FeatureFlagDaoFake())
    )

  beforeEach {
    appSessionManager.reset()
    feeBumpAllowShrinkingChecker.reset()
    bdkBumpFeeTxBuilder.reset()
    bdkWallet.reset()
    bitcoinBlockchain.reset()
  }

  test("Balance initialization") {
    val wallet = buildWallet(createBackgroundScope())
    wallet.balance().test {
      wallet.initializeBalanceAndTransactions()
      awaitItem().shouldBe(BitcoinBalance.ZeroBalance)
    }
  }

  test("Transactions initialization") {
    val wallet = buildWallet(createBackgroundScope())
    wallet.transactions().test {
      wallet.initializeBalanceAndTransactions()
      awaitItem().shouldBeEmpty()
    }
  }

  test("syncs do not occur while app is backgrounded") {
    val backgroundScope = createBackgroundScope()
    val wallet = buildWallet(backgroundScope)
    appSessionManager.appDidEnterBackground()
    backgroundScope.launch {
      wallet.launchPeriodicSync(scope = this, interval = syncFrequency)
    }
    delay(syncFrequency)
    bdkWalletSyncer.syncCalls.awaitNoEvents()

    appSessionManager.appDidEnterForeground()

    bdkWalletSyncer.syncCalls.awaitItem()
  }

  test("speed up psbt sets allow_shrinking if enabled") {
    val bdkScript = BdkScriptMock("blah".encodeUtf8().toUByteList())
    feeBumpAllowShrinkingChecker.shrinkingOutput = bdkScript

    val wallet = buildWallet(createBackgroundScope())
    wallet.createSignedPsbt(
      constructionType = FeeBump(
        txid = "some-txid",
        feeRate = FeeRate(1f)
      )
    )

    bdkBumpFeeTxBuilder.allowShrinkingScript
      .shouldNotBeNull()
      .shouldBe(bdkScript)
  }

  test("speed up psbt does not set allow_shrinking if disabled") {
    feeBumpAllowShrinkingChecker.shrinkingOutput = null

    val wallet = buildWallet(createBackgroundScope())
    wallet.createSignedPsbt(
      constructionType = FeeBump(
        txid = "some-txid",
        feeRate = FeeRate(1f)
      )
    )

    bdkBumpFeeTxBuilder.allowShrinkingScript
      .shouldBeNull()
  }

  test("fee bump with drain is rejected for legacy spending wallet") {
    val wallet = buildWallet(createBackgroundScope())
    val result = wallet.createSignedPsbt(
      constructionType = FeeBumpWithDrain(
        txid = "some-txid",
        feeRate = FeeRate(1f),
        drainToScript = BdkScriptMock()
      )
    )

    result.shouldBeErrOfType<Error>()
      .message
      .shouldBe("FeeBumpWithDrain is not supported in legacy SpendingWalletImpl")
  }

  test("cpfp with MinRelayRate builds psbt successfully") {
    val wallet = buildWallet(createBackgroundScope())
    val result = wallet.createSignedPsbt(
      constructionType = Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = someBitcoinAddress,
        feePolicy = FeePolicy.MinRelayRate
      )
    )

    result.isOk.shouldBe(true)
  }

  test("cpfp with Rate fee policy builds psbt successfully") {
    val wallet = buildWallet(createBackgroundScope())
    val result = wallet.createSignedPsbt(
      constructionType = Cpfp(
        utxoOutpoint = BdkOutPointMock,
        recipientAddress = someBitcoinAddress,
        feePolicy = FeePolicy.Rate(FeeRate(5f))
      )
    )

    result.isOk.shouldBe(true)
  }

  context("coinbase maturity") {
    val coinbaseHeight = 800L
    val coinbaseOutPoint = BdkOutPoint(txid = "coinbase-txid", vout = 0u)
    val regularOutPoint = BdkOutPoint(txid = "regular-txid", vout = 0u)
    val coinbaseUtxo = BdkUtxo(outPoint = coinbaseOutPoint, txOut = BdkTxOutMock, isSpent = false)
    val regularUtxo = BdkUtxo(outPoint = regularOutPoint, txOut = BdkTxOutMock, isSpent = false)
    val manualSelection = CoinSelectionStrategy.ManuallySelected(
      setOf(coinbaseOutPoint, regularOutPoint)
    )

    fun transactionDetails(
      txid: String,
      inputs: List<BdkTxIn>,
    ) = BdkTransactionDetails(
      transaction = BdkTransactionMock(input = inputs),
      fee = null as BigInteger?,
      received = BigInteger.ZERO,
      sent = BigInteger.ZERO,
      txid = txid,
      confirmationTime = BdkBlockTime(height = coinbaseHeight, timestampEpochSeconds = 0)
    )

    val coinbaseInput = BdkTxIn(
      outpoint = BdkOutPoint(txid = "0".repeat(64), vout = UInt.MAX_VALUE),
      sequence = 0u,
      witness = emptyList()
    )
    val spendingInput = BdkTxIn(
      outpoint = BdkOutPoint(txid = "parent-txid", vout = 1u),
      sequence = 0u,
      witness = emptyList()
    )

    beforeTest {
      bdkWallet.listUnspentBlockingResult = BdkResult.Ok(listOf(coinbaseUtxo, regularUtxo))
      bdkWallet.listTransactionsResult = BdkResult.Ok(
        listOf(
          transactionDetails(txid = coinbaseOutPoint.txid, inputs = listOf(coinbaseInput)),
          transactionDetails(txid = regularOutPoint.txid, inputs = listOf(spendingInput))
        )
      )
    }

    test("unspent outputs report coinbase status and confirmation height of coinbase outputs") {
      val wallet = buildWallet(createBackgroundScope())

      wallet.unspentOutputs().test {
        wallet.initializeBalanceAndTransactions()

        awaitItem().shouldBe(
          listOf(
            coinbaseUtxo.copy(isCoinbase = true, confirmationHeight = coinbaseHeight),
            regularUtxo
          )
        )
      }
    }

    test("reading unspent outputs reuses the transactions that were already listed") {
      val wallet = buildWallet(createBackgroundScope())

      wallet.sync().isOk.shouldBe(true)
      bdkWalletSyncer.syncCalls.awaitItem()

      bdkWallet.listTransactionsCalls.shouldBe(1)
      bdkWallet.listUnspentCalls.shouldBe(1)
    }

    test("a sync of a wallet without coinbase outputs lists transactions once") {
      bdkWallet.listTransactionsResult = BdkResult.Ok(
        listOf(transactionDetails(txid = regularOutPoint.txid, inputs = listOf(spendingInput)))
      )
      bdkWallet.listUnspentBlockingResult = BdkResult.Ok(listOf(regularUtxo))
      val wallet = buildWallet(createBackgroundScope())

      wallet.sync().isOk.shouldBe(true)
      bdkWalletSyncer.syncCalls.awaitItem()

      bdkWallet.listTransactionsCalls.shouldBe(1)
      bdkWallet.listUnspentCalls.shouldBe(1)
    }

    test("building a psbt after a sync does not list the wallet again") {
      bitcoinBlockchain.latestBlockHeight = Ok(coinbaseHeight + 98)
      val wallet = buildWallet(createBackgroundScope())
      wallet.sync().isOk.shouldBe(true)
      bdkWalletSyncer.syncCalls.awaitItem()

      wallet.createPsbt(
        recipientAddress = someBitcoinAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(1f)),
        coinSelectionStrategy = manualSelection
      ).shouldBeErrOfType<ImmatureCoinbaseUtxosError>()

      bdkWallet.listTransactionsCalls.shouldBe(1)
      bdkWallet.listUnspentCalls.shouldBe(1)
    }

    test("building a psbt before any sync reads the wallet once to check the selection") {
      bitcoinBlockchain.latestBlockHeight = Ok(coinbaseHeight + 98)
      val wallet = buildWallet(createBackgroundScope())

      wallet.createPsbt(
        recipientAddress = someBitcoinAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(1f)),
        coinSelectionStrategy = manualSelection
      ).shouldBeErrOfType<ImmatureCoinbaseUtxosError>()

      bdkWallet.listTransactionsCalls.shouldBe(1)
      bdkWallet.listUnspentCalls.shouldBe(1)
    }

    test("manual selection with an immature coinbase output fails with a typed error") {
      bitcoinBlockchain.latestBlockHeight = Ok(coinbaseHeight + 98)
      val wallet = buildWallet(createBackgroundScope())
      wallet.initializeBalanceAndTransactions()

      val createPsbtError = wallet.createPsbt(
        recipientAddress = someBitcoinAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(1f)),
        coinSelectionStrategy = manualSelection
      ).shouldBeErrOfType<ImmatureCoinbaseUtxosError>()
      createPsbtError.outPoints.shouldBe(setOf(coinbaseOutPoint))

      wallet.createSignedPsbt(
        constructionType = Regular(
          recipientAddress = someBitcoinAddress,
          amount = BitcoinTransactionSendAmount.SendAll,
          feePolicy = FeePolicy.Rate(FeeRate(1f)),
          coinSelectionStrategy = manualSelection
        )
      ).shouldBeErrOfType<ImmatureCoinbaseUtxosError>()
    }

    test("manual selection with a mature coinbase output builds a psbt") {
      bitcoinBlockchain.latestBlockHeight = Ok(coinbaseHeight + 99)
      val wallet = buildWallet(createBackgroundScope())
      wallet.initializeBalanceAndTransactions()

      wallet.createPsbt(
        recipientAddress = someBitcoinAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(1f)),
        coinSelectionStrategy = manualSelection
      ).isOk.shouldBe(true)
    }

    test("manual selection without coinbase outputs does not look up the chain tip") {
      bitcoinBlockchain.latestBlockHeight = Err(someBdkError)
      val wallet = buildWallet(createBackgroundScope())
      wallet.initializeBalanceAndTransactions()

      wallet.createPsbt(
        recipientAddress = someBitcoinAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(1f)),
        coinSelectionStrategy = CoinSelectionStrategy.ManuallySelected(setOf(regularOutPoint))
      ).isOk.shouldBe(true)
    }

    test("manual selection with a coinbase output fails when the chain tip is unavailable") {
      bitcoinBlockchain.latestBlockHeight = Err(someBdkError)
      val wallet = buildWallet(createBackgroundScope())
      wallet.initializeBalanceAndTransactions()

      wallet.createPsbt(
        recipientAddress = someBitcoinAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(1f)),
        coinSelectionStrategy = manualSelection
      ).shouldBeErrOfType<BdkError>()
    }

    test("draining an immature coinbase output fails with a typed error") {
      bitcoinBlockchain.latestBlockHeight = Ok(coinbaseHeight + 98)
      val wallet = buildWallet(createBackgroundScope())
      wallet.initializeBalanceAndTransactions()

      wallet.createSignedPsbt(
        constructionType = DrainAllFromUtxos(
          recipientAddress = someBitcoinAddress,
          feePolicy = FeePolicy.Rate(FeeRate(1f)),
          utxos = setOf(coinbaseUtxo, regularUtxo)
        )
      ).shouldBeErrOfType<ImmatureCoinbaseUtxosError>()
        .outPoints.shouldBe(setOf(coinbaseOutPoint))
    }

    test("a UTXO newer than the last history read is classified from a fresh read") {
      val coinbaseHistory = bdkWallet.listTransactionsResult
      val coinbaseUtxos = bdkWallet.listUnspentBlockingResult
      bdkWallet.listTransactionsResult = BdkResult.Ok(
        listOf(transactionDetails(txid = regularOutPoint.txid, inputs = listOf(spendingInput)))
      )
      // Another sync applies the coinbase output between this read's history and UTXO reads.
      bdkWallet.afterListTransactions = {
        bdkWallet.listTransactionsResult = coinbaseHistory
        bdkWallet.listUnspentBlockingResult = coinbaseUtxos
      }
      bdkWallet.listUnspentBlockingResult = BdkResult.Ok(listOf(regularUtxo))
      val wallet = buildWallet(createBackgroundScope())

      wallet.unspentOutputs().test {
        wallet.initializeBalanceAndTransactions()

        awaitItem().shouldBe(
          listOf(
            coinbaseUtxo.copy(isCoinbase = true, confirmationHeight = coinbaseHeight),
            regularUtxo
          )
        )
      }

      bdkWallet.listTransactionsCalls.shouldBe(2)
    }

    test("automatic coin selection does not check coinbase maturity") {
      bitcoinBlockchain.latestBlockHeight = Err(someBdkError)
      val wallet = buildWallet(createBackgroundScope())
      wallet.initializeBalanceAndTransactions()

      wallet.createPsbt(
        recipientAddress = someBitcoinAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(1f)),
        coinSelectionStrategy = CoinSelectionStrategy.Default
      ).isOk.shouldBe(true)
    }
  }
})
