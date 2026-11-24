package build.wallet.recovery.sweep

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.utxo.WalletUtxo
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.money.BitcoinMoney
import build.wallet.recovery.sweep.SweepCoinStatus.AwaitingConfirmation
import build.wallet.recovery.sweep.SweepCoinStatus.ImmatureCoinbase
import build.wallet.recovery.sweep.SweepCoinStatus.Plannable
import build.wallet.recovery.sweep.SweepCoinStatus.SpentByOurSweep
import build.wallet.recovery.sweep.SweepCoinStatus.Unaffordable
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class SweepCoinPlannerTests : FunSpec({
  val oneSatPerVByte = FeeRate(1f)
  val twoSatsPerVByte = FeeRate(2f)
  val tenSatsPerVByte = FeeRate(10f)

  fun coin(
    vout: UInt,
    sats: ULong,
    isSpent: Boolean = false,
    isCoinbase: Boolean = false,
    confirmationHeight: Long? = null,
  ) = BdkUtxo(
    outPoint = BdkOutPoint(txid = "txid", vout = vout),
    txOut = BdkTxOut(value = sats, scriptPubkey = BdkScriptMock()),
    isSpent = isSpent,
    isCoinbase = isCoinbase,
    confirmationHeight = confirmationHeight
  )

  fun walletUtxo(utxo: BdkUtxo) =
    WalletUtxo(utxo = utxo, sourceTransaction = null, labels = emptySet(), isFrozen = false)

  fun utxos(
    confirmed: List<BdkUtxo> = emptyList(),
    unconfirmed: List<BdkUtxo> = emptyList(),
  ) = WalletUtxos(confirmed.map(::walletUtxo), unconfirmed.map(::walletUtxo))

  fun classify(
    utxos: WalletUtxos,
    feeRate: FeeRate = oneSatPerVByte,
    ownUnconfirmedInputs: Set<BdkOutPoint> = emptySet(),
    chainTipHeight: Long? = null,
    policy: SmallCoinPolicy = SmallCoinPolicy.Default,
  ) = SweepCoinPlanner.classify(
    utxos = utxos,
    feeRate = feeRate,
    ownUnconfirmedInputs = ownUnconfirmedInputs,
    chainTipHeight = chainTipHeight,
    policy = policy
  )

  // A one-coin sweep pays 158 sats at 1 sat/vB and 1,575 at 10, so the smallest coin that leaves
  // 330 sats is 488 and 1,905.
  listOf(
    Triple(oneSatPerVByte, 488uL, 158L),
    Triple(tenSatsPerVByte, 1_905uL, 1_575L)
  ).forEach { (feeRate, smallest, fee) ->
    test("at ${feeRate.satsPerVByte} sat/vB a $smallest-sat coin moves and one sat less doesn't") {
      val coins = classify(
        utxos(confirmed = listOf(coin(0u, smallest), coin(1u, smallest - 1uL))),
        feeRate = feeRate
      )

      coins.map { it.status }.shouldContainExactly(
        Plannable(soloFee = BitcoinMoney.sats(fee), isSmall = true),
        Unaffordable(soloFee = BitcoinMoney.sats(fee))
      )
    }
  }

  test("a coin's status follows the fee rate of each round") {
    val utxos = utxos(confirmed = listOf(coin(0u, 488uL)))

    classify(utxos, feeRate = oneSatPerVByte).single().status.shouldBeInstanceOf<Plannable>()
    classify(utxos, feeRate = twoSatsPerVByte).single().status.shouldBeInstanceOf<Unaffordable>()
    classify(utxos, feeRate = oneSatPerVByte).single().status.shouldBeInstanceOf<Plannable>()
  }

  test("an unconfirmed coin waits and doesn't hold the sweep open") {
    val coins = classify(utxos(unconfirmed = listOf(coin(0u, 100_000uL))))

    coins.single().status.shouldBe(AwaitingConfirmation)
    coins.plannable().shouldBeEmpty()
  }

  test("a coinbase coin is immature until its 100th confirmation") {
    val coinbase = coin(0u, 100_000uL, isCoinbase = true, confirmationHeight = 1_000)
    val utxos = utxos(confirmed = listOf(coinbase))

    val immature = classify(utxos, chainTipHeight = 1_098)
    immature.single().status.shouldBe(ImmatureCoinbase(maturesAtHeight = 1_099))
    immature.plannable().shouldBeEmpty()

    classify(utxos, chainTipHeight = 1_099).single().status.shouldBeInstanceOf<Plannable>()
  }

  test("a coinbase coin counts as immature while the chain tip is unknown") {
    val coinbase = coin(0u, 100_000uL, isCoinbase = true, confirmationHeight = 1_000)

    classify(utxos(confirmed = listOf(coinbase)), chainTipHeight = null)
      .single().status.shouldBe(ImmatureCoinbase(maturesAtHeight = 1_099))
  }

  test("a coin spent by our own sweep is reported as such, even when the wallet calls it spent") {
    val listed = coin(0u, 100_000uL)
    val spent = coin(1u, 100_000uL, isSpent = true)

    classify(
      utxos(confirmed = listOf(listed, spent)),
      ownUnconfirmedInputs = setOf(listed.outPoint, spent.outPoint)
    ).map { it.status }.shouldContainExactly(SpentByOurSweep, SpentByOurSweep)
  }

  test("a coin some other transaction spends is left out") {
    classify(utxos(confirmed = listOf(coin(0u, 100_000uL, isSpent = true)))).shouldBeEmpty()
  }

  test("a coin is small when its fee share or its value crosses the policy") {
    val policy = SmallCoinPolicy(maxFeeShare = 0.01, minSats = 50_000)
    // 158 sats is 1.58% of 10,000 and 0.158% of 100,000.
    val coins = classify(
      utxos(confirmed = listOf(coin(0u, 10_000uL), coin(1u, 40_000uL), coin(2u, 100_000uL))),
      policy = policy
    )

    coins.map { (it.status as Plannable).isSmall }.shouldContainExactly(true, true, false)
  }

  test("leaving behind is exactly the coins that can't pay their own fee") {
    val coins = classify(
      utxos(
        confirmed = listOf(coin(0u, 400uL), coin(1u, 450uL), coin(2u, 10_000uL)),
        unconfirmed = listOf(coin(3u, 300uL))
      )
    )

    val leavingBehind = coins.leavingBehind()
    leavingBehind.map { it.outPoint.vout }.shouldContainExactly(0u, 1u)
    leavingBehind.totalAmount().shouldBe(BitcoinMoney.sats(850))
    coins.plannable().map { it.outPoint.vout }.shouldContainExactly(2u)
  }
})
