package build.wallet.recovery.sweep

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.utxo.ManualSelectionFee
import build.wallet.bitcoin.utxo.MultisigTransactionSize
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.money.BitcoinMoney
import build.wallet.recovery.sweep.SweepCoinStatus.AwaitingConfirmation
import build.wallet.recovery.sweep.SweepCoinStatus.ImmatureCoinbase
import build.wallet.recovery.sweep.SweepCoinStatus.Plannable
import build.wallet.recovery.sweep.SweepCoinStatus.SpentByOurSweep
import build.wallet.recovery.sweep.SweepCoinStatus.Unaffordable

/**
 * A coin on an old keyset, and whether a sweep that moves each coin in its own transaction can
 * move it this round.
 */
data class SweepCoin(
  val outPoint: BdkOutPoint,
  val amount: BitcoinMoney,
  val status: SweepCoinStatus,
)

sealed interface SweepCoinStatus {
  /**
   * Moves alone at this round's fee rate, paying [soloFee]. [isSmall] coins still move alone; it
   * only groups them in the UI.
   */
  data class Plannable(val soloFee: BitcoinMoney, val isSmall: Boolean) : SweepCoinStatus

  /**
   * Can't pay [soloFee] and still leave a P2WSH output above dust at this round's fee rate, so it
   * stays on the old keyset. It's worked out again every round, so it can become [Plannable] when
   * fees drop.
   */
  data class Unaffordable(val soloFee: BitcoinMoney) : SweepCoinStatus

  /** Spent by one of our sweep transactions that hasn't confirmed or been evicted yet. */
  data object SpentByOurSweep : SweepCoinStatus

  /** The coin itself isn't confirmed, so it can vanish if its parent is replaced or evicted. */
  data object AwaitingConfirmation : SweepCoinStatus

  /**
   * A coinbase coin that can't be spent yet. It can be spent from [maturesAtHeight], or that's
   * null when the coin's confirmation height is unknown.
   */
  data class ImmatureCoinbase(val maturesAtHeight: Long?) : SweepCoinStatus
}

/**
 * When a [Plannable] coin counts as small: its one-coin fee is more than [maxFeeShare] of its
 * value, or it's under [minSats].
 */
data class SmallCoinPolicy(
  val maxFeeShare: Double,
  val minSats: Long,
) {
  companion object {
    // Placeholder until product sets the threshold (BKW-2842).
    val Default = SmallCoinPolicy(maxFeeShare = 0.1, minSats = 0)
  }
}

object SweepCoinPlanner {
  /**
   * Classifies each of an old keyset's coins for a sweep round at [feeRate]. Pass the same rate
   * the round's transactions are built at, so the plan and the build agree. The build stays the
   * source of truth: a coin it can't fund is [Unaffordable] for that round, whatever this says.
   *
   * The caller only passes coins of keysets it can sign for. Checked in order: spent by our own
   * sweep, confirmed and mature, then affordable alone.
   *
   * @param ownUnconfirmedInputs inputs of our sweep transactions that haven't confirmed or been
   * evicted.
   * @param chainTipHeight the current block height, only needed when a coin is a coinbase output.
   * While it's null, every coinbase coin counts as immature.
   * @return a coin for each of [utxos] that isn't spent by a transaction other than our sweep.
   */
  fun classify(
    utxos: WalletUtxos,
    feeRate: FeeRate,
    ownUnconfirmedInputs: Set<BdkOutPoint>,
    chainTipHeight: Long? = null,
    policy: SmallCoinPolicy = SmallCoinPolicy.Default,
  ): List<SweepCoin> {
    val confirmed = utxos.confirmed.map { it.utxo to true }
    val unconfirmed = utxos.unconfirmed.map { it.utxo to false }
    return (confirmed + unconfirmed)
      .filterNot { (utxo, _) -> utxo.isSpent && utxo.outPoint !in ownUnconfirmedInputs }
      .map { (utxo, isConfirmed) ->
        val outPoint = utxo.outPoint
        val status = when {
          outPoint in ownUnconfirmedInputs -> SpentByOurSweep
          !isConfirmed -> AwaitingConfirmation
          utxo.isImmatureCoinbase(chainTipHeight) -> ImmatureCoinbase(utxo.maturesAtHeight())
          else -> affordability(utxo, feeRate, policy)
        }
        SweepCoin(outPoint, BitcoinMoney.sats(utxo.txOut.value), status)
      }
  }

  private fun affordability(
    utxo: BdkUtxo,
    feeRate: FeeRate,
    policy: SmallCoinPolicy,
  ): SweepCoinStatus {
    val sats = utxo.txOut.value.toLong()
    val soloFee = ManualSelectionFee.estimate(
      inputCount = 1,
      selectedAmount = BitcoinMoney.sats(utxo.txOut.value),
      sendAmount = BitcoinTransactionSendAmount.SendAll,
      feeRate = feeRate
    )
    val feeSats = soloFee.fractionalUnitValue.longValue()
    // A sweep pays our own P2WSH address, so its output only has to clear the P2WSH dust limit.
    if (sats - feeSats < MultisigTransactionSize.P2WSH_DUST_LIMIT_SATS) {
      return Unaffordable(soloFee)
    }
    val isSmall = feeSats.toDouble() / sats > policy.maxFeeShare || sats < policy.minSats
    return Plannable(soloFee, isSmall)
  }

  private fun BdkUtxo.isImmatureCoinbase(chainTipHeight: Long?): Boolean =
    isCoinbase && (chainTipHeight == null || isImmatureCoinbase(chainTipHeight))

  private fun BdkUtxo.maturesAtHeight(): Long? =
    confirmationHeight?.let { it + BdkUtxo.COINBASE_MATURITY - 1 }
}

/** The coins that move this round. A sweep is complete when there are none. */
fun List<SweepCoin>.plannable(): List<SweepCoin> = filter { it.status is Plannable }

/** The coins that can't pay their own fee at this round's rate: what the sweep leaves behind. */
fun List<SweepCoin>.leavingBehind(): List<SweepCoin> = filter { it.status is Unaffordable }

fun List<SweepCoin>.totalAmount(): BitcoinMoney =
  fold(BitcoinMoney.zero()) { total, coin -> total + coin.amount }
