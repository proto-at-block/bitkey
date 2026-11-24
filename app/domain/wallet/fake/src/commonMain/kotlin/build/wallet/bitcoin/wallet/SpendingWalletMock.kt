package build.wallet.bitcoin.wallet

import app.cash.turbine.Turbine
import app.cash.turbine.plusAssign
import build.wallet.bdk.bindings.BdkScript
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.BitcoinNetworkType.SIGNET
import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.address.BitcoinAddressInfo
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.balance.BitcoinBalance
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransaction
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.spending.SpendingKeyset
import build.wallet.money.BitcoinMoney
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.datetime.Instant
import kotlin.time.Duration

class SpendingWalletMock(
  val turbine: (String) -> Turbine<Any>,
  override val identifier: String = "mock-wallet",
  override val networkType: BitcoinNetworkType = SIGNET,
) : SpendingWallet {
  val initializeCalls = turbine("$identifier: initializeBalanceAndTransactions calls")
  val launchPeriodicSyncCalls = turbine("$identifier: launchPeriodicSync calls")
  val syncCalls = turbine("$identifier: sync calls")

  override suspend fun initializeBalanceAndTransactions() {
    initializeCalls.add(Unit)
    balanceFlow.value = BitcoinBalance.ZeroBalance
    transactionsFlow.value = emptyList()
    unspentOutputsFlow.value = emptyList()
  }

  var syncResult: Result<Unit, Error> = Ok(Unit)

  override suspend fun sync(): Result<Unit, Error> {
    syncCalls.add(Unit)
    return syncResult
  }

  /** Recorded in [syncCalls] as [WideLookaheadSync], so tests can tell it apart from [sync]. */
  override suspend fun syncWithWideLookahead(): Result<Unit, Error> {
    syncCalls.add(WideLookaheadSync)
    return Ok(Unit)
  }

  var fullScanResult: Result<Unit, Error> = Ok(Unit)

  /** Recorded in [syncCalls] as [FullScan], so tests can tell it apart from an ordinary sync. */
  override suspend fun fullScan(): Result<Unit, Error> {
    syncCalls.add(FullScan)
    return fullScanResult
  }

  data object FullScan

  data object WideLookaheadSync

  override fun launchPeriodicSync(
    scope: CoroutineScope,
    interval: Duration,
  ): Job {
    launchPeriodicSyncCalls.add(Unit)
    return Job()
  }

  var newAddressResult: Result<BitcoinAddress, Error> = Ok(someBitcoinAddress)

  override suspend fun getNewAddress(): Result<BitcoinAddress, Error> {
    return newAddressResult
  }

  var newAddressInfoResult: Result<BitcoinAddressInfo, Error> =
    Ok(BitcoinAddressInfo(address = someBitcoinAddress, index = 0u))

  /** Answers the next calls to [getNewAddressInfo] in order, before [newAddressInfoResult]. */
  val newAddressInfoResults = mutableListOf<Result<BitcoinAddressInfo, Error>>()

  override suspend fun getNewAddressInfo(): Result<BitcoinAddressInfo, Error> {
    return newAddressInfoResults.removeFirstOrNull() ?: newAddressInfoResult
  }

  var peekAddressResult: Result<BitcoinAddress, Error> = Ok(someBitcoinAddress)

  override suspend fun peekAddress(index: UInt): Result<BitcoinAddress, Error> {
    return peekAddressResult
  }

  var revealAddressResult: Result<BitcoinAddress, Error> = Ok(someBitcoinAddress)

  override suspend fun revealAddress(index: UInt): Result<BitcoinAddress, Error> {
    return revealAddressResult
  }

  var lastUnusedAddressResult: Result<BitcoinAddress, Error> = Ok(someBitcoinAddress)

  override suspend fun getLastUnusedAddress(): Result<BitcoinAddress, Error> {
    return lastUnusedAddressResult
  }

  var isMineResult: Result<Boolean, Error> = Ok(false)

  override suspend fun isMine(address: BitcoinAddress): Result<Boolean, Error> {
    return isMineResult
  }

  override suspend fun isMine(scriptPubKey: BdkScript): Result<Boolean, Error> {
    return isMineResult
  }

  var balanceFlow = MutableStateFlow<BitcoinBalance?>(null)

  override fun balance(): Flow<BitcoinBalance> = balanceFlow.filterNotNull()

  var transactionsFlow = MutableStateFlow<List<BitcoinTransaction>?>(null)

  override fun transactions(): Flow<List<BitcoinTransaction>> = transactionsFlow.filterNotNull()

  var unspentOutputsFlow = MutableStateFlow<List<BdkUtxo>?>(null)

  override fun unspentOutputs(): Flow<List<BdkUtxo>> = unspentOutputsFlow.filterNotNull()

  val signPsbtCalls = turbine("$identifier: sign psbt calls for wallet")
  var signPsbtResult: Result<Psbt, Throwable>? = null

  override suspend fun signPsbt(psbt: Psbt): Result<Psbt, Throwable> {
    signPsbtCalls += psbt
    signPsbtResult?.let { return it }
    return Ok(psbt.copy(base64 = "${psbt.base64} ${signature(identifier)}"))
  }

  val reservedChange = mutableListOf<Psbt>()

  override suspend fun reserveChange(psbt: Psbt): Result<Unit, Error> {
    reservedChange += psbt
    return Ok(Unit)
  }

  val recordedBroadcasts = mutableListOf<Psbt>()

  override suspend fun recordBroadcastTransaction(
    psbt: Psbt,
    broadcastTime: Instant,
  ): Result<Unit, Error> {
    recordedBroadcasts += psbt
    return Ok(Unit)
  }

  fun reset() {
    syncResult = Ok(Unit)
    fullScanResult = Ok(Unit)
    reservedChange.clear()
    recordedBroadcasts.clear()
    newAddressResult = Ok(someBitcoinAddress)
    newAddressInfoResult = Ok(BitcoinAddressInfo(address = someBitcoinAddress, index = 0u))
    newAddressInfoResults.clear()
    peekAddressResult = Ok(someBitcoinAddress)
    revealAddressResult = Ok(someBitcoinAddress)
    balanceFlow.value = null
    transactionsFlow.value = null
    unspentOutputsFlow.value = null
    signPsbtResult = null
    createSignedPsbtResult = null
    createSignedPsbtResults.clear()
    createSignedPsbtResultsByFeeRate.clear()
    lastCreateSignedPsbtConstructionType = null
    createPsbtResult = null
    createPsbtResults.clear()
    createPsbtResultsByFeePolicy.clear()
    lastCreatePsbtCoinSelectionStrategy = null
    createPsbtCoinSelectionStrategies.clear()
    createPsbtResultsByCoinSelectionStrategy.clear()
    isMineResult = Ok(false)
  }

  var createPsbtResult: Result<Psbt, Throwable>? = null
  var lastCreatePsbtCoinSelectionStrategy: CoinSelectionStrategy? = null

  /** Every strategy [createPsbt] was called with, in order. */
  val createPsbtCoinSelectionStrategies = mutableListOf<CoinSelectionStrategy>()

  /** Takes precedence over the other [createPsbt] results. */
  val createPsbtResultsByCoinSelectionStrategy =
    mutableMapOf<CoinSelectionStrategy, Result<Psbt, Throwable>>()
  val createPsbtResults =
    mutableMapOf<BitcoinAddress, Result<Psbt, Throwable>>()
  val createPsbtResultsByFeePolicy =
    mutableMapOf<FeePolicy, Result<Psbt, Throwable>>()

  override suspend fun createPsbt(
    recipientAddress: BitcoinAddress,
    amount: BitcoinTransactionSendAmount,
    feePolicy: FeePolicy,
    coinSelectionStrategy: CoinSelectionStrategy,
  ): Result<Psbt, Throwable> {
    lastCreatePsbtCoinSelectionStrategy = coinSelectionStrategy
    createPsbtCoinSelectionStrategies += coinSelectionStrategy
    createPsbtResultsByCoinSelectionStrategy[coinSelectionStrategy]?.let { return it }
    createPsbtResultsByFeePolicy[feePolicy]?.let { return it }
    createPsbtResult?.let { return it }
    createPsbtResults[recipientAddress]?.let { return it }
    val feeAmount = when (feePolicy) {
      is FeePolicy.Absolute -> feePolicy.fee.amount
      else -> BitcoinMoney.btc(BigDecimal.TEN)
    }

    return Ok(
      Psbt(
        id = "psbt-id",
        base64 = "some-base-64",
        fee = Fee(feeAmount),
        vsize = 10000,
        numOfInputs = 1,
        amountSats = 10000UL
      )
    )
  }

  var createSignedPsbtResult: Result<Psbt, Throwable>? = null
  val createSignedPsbtResults =
    mutableMapOf<BitcoinAddress, Result<Psbt, Throwable>>()
  val createSignedPsbtResultsByFeeRate =
    mutableMapOf<FeeRate, Result<Psbt, Throwable>>()
  var lastCreateSignedPsbtConstructionType: SpendingWallet.PsbtConstructionMethod? = null

  override suspend fun createSignedPsbt(
    constructionType: SpendingWallet.PsbtConstructionMethod,
  ): Result<Psbt, Throwable> {
    lastCreateSignedPsbtConstructionType = constructionType
    createSignedPsbtResult?.let { return it }

    if (constructionType is SpendingWallet.PsbtConstructionMethod.Regular) {
      createSignedPsbtResults[constructionType.recipientAddress]?.let { return it }
      (constructionType.feePolicy as? FeePolicy.Rate)?.let { policy ->
        createSignedPsbtResultsByFeeRate[policy.feeRate]?.let { return it }
      }
    }

    val feeAmount = if (constructionType is SpendingWallet.PsbtConstructionMethod.Regular) {
      when (val policy = constructionType.feePolicy) {
        is FeePolicy.Absolute -> policy.fee.amount
        else -> BitcoinMoney.btc(BigDecimal.TEN)
      }
    } else {
      BitcoinMoney.btc(BigDecimal.TEN)
    }

    return Ok(
      Psbt(
        id = "psbt-id",
        base64 = "some-base-64",
        fee = Fee(feeAmount),
        vsize = 10000,
        numOfInputs = 1,
        amountSats = 10000UL
      )
    )
  }

  override suspend fun isBalanceSpendable(): Result<Boolean, Error> {
    return Ok(true)
  }
}

private fun signature(localId: String) = "is_app_signed($localId)"

fun Psbt.isAppSignedWithKeyset(keyset: SpendingKeyset) = base64.contains(signature(keyset.localId))
