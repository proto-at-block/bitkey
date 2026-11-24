package build.wallet.bitcoin.utxo

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.money.BitcoinMoney

/**
 * A coin the customer could pick for a send. Pending coins can be picked, as automatic
 * selection spends them too.
 */
data class SelectableUtxo(
  val outPoint: BdkOutPoint,
  val amount: BitcoinMoney,
  val confirmationStatus: UtxoSelectionConfirmationStatus,
  val isSpent: Boolean,
  val isFrozen: Boolean = false,
  val isImmatureCoinbase: Boolean = false,
) {
  val eligibilityReasons: Set<UtxoSelectionEligibilityReason>
    get() = buildSet {
      if (isSpent) {
        add(UtxoSelectionEligibilityReason.AlreadySpent)
      }
      if (isFrozen) {
        add(UtxoSelectionEligibilityReason.Frozen)
      }
      if (isImmatureCoinbase) {
        add(UtxoSelectionEligibilityReason.ImmatureCoinbase)
      }
    }

  val isSelectable: Boolean
    get() = eligibilityReasons.isEmpty()
}

enum class UtxoSelectionConfirmationStatus {
  Confirmed,
  Unconfirmed,
}

enum class UtxoSelectionEligibilityReason {
  AlreadySpent,

  /**
   * The customer froze this UTXO. It can't be selected until they unfreeze it.
   */
  Frozen,

  /**
   * A coinbase output that hasn't reached maturity. The network rejects spends of it.
   */
  ImmatureCoinbase,
}

enum class UtxoSelectionInvalidReason {
  NoUtxosSelected,
  ContainsIneligibleUtxos,

  /**
   * A selected outpoint is no longer in the wallet's UTXO set, for example because it was spent
   * elsewhere and dropped out on the latest sync. The strict tx builder would reject it.
   */
  ContainsUnavailableUtxos,
  CannotEstimateFee,
  BelowTarget,
}

data class SelectedUtxoRowState(
  val utxo: SelectableUtxo,
  val isSelected: Boolean,
) {
  val outPoint: BdkOutPoint get() = utxo.outPoint
  val isSelectable: Boolean get() = utxo.isSelectable
}

data class UtxoSelectionState(
  val utxos: List<SelectedUtxoRowState>,
  val selectedOutPoints: Set<BdkOutPoint>,
  val selectedCount: Int,
  val spendableSelectedCount: Int,
  val selectedAmount: BitcoinMoney,
  val estimatedFee: BitcoinMoney?,
  val requiredAmount: BitcoinMoney?,
  val shortfall: BitcoinMoney?,
  val estimatedChange: BitcoinMoney?,
  val invalidReasons: Set<UtxoSelectionInvalidReason>,
) {
  val canProceed: Boolean get() = invalidReasons.isEmpty()

  fun toggledSelection(outPoint: BdkOutPoint): Set<BdkOutPoint> =
    if (outPoint in selectedOutPoints) {
      selectedOutPoints - outPoint
    } else {
      selectedOutPoints + outPoint
    }
}

object UtxoSelectionCalculator {
  fun calculate(
    utxos: Iterable<SelectableUtxo>,
    selectedOutPoints: Set<BdkOutPoint>,
    sendAmount: BitcoinTransactionSendAmount,
    estimatedFee: BitcoinMoney?,
  ): UtxoSelectionState {
    val selectedUtxos = utxos
      .map { utxo ->
        SelectedUtxoRowState(
          utxo = utxo,
          isSelected = utxo.outPoint in selectedOutPoints
        )
      }
      .toList()
    val selectedRows = selectedUtxos.filter { row -> row.isSelected }
    val hasUnavailableSelection = selectedRows.size < selectedOutPoints.size
    val spendableSelectedRows = selectedRows.filter { row -> row.isSelectable }
    val selectedAmount = spendableSelectedRows.sumBitcoin { row -> row.utxo.amount }
    val requiredAmount = when (sendAmount) {
      is BitcoinTransactionSendAmount.ExactAmount -> estimatedFee?.let { fee -> sendAmount.money + fee }
      BitcoinTransactionSendAmount.SendAll -> null
    }
    val shortfall = requiredAmount?.positiveDifferenceFrom(selectedAmount)
    val estimatedChange = requiredAmount?.let { selectedAmount.positiveDifferenceFrom(it) }

    return UtxoSelectionState(
      utxos = selectedUtxos,
      selectedOutPoints = selectedOutPoints,
      selectedCount = selectedRows.size,
      spendableSelectedCount = spendableSelectedRows.size,
      selectedAmount = selectedAmount,
      estimatedFee = estimatedFee,
      requiredAmount = requiredAmount,
      shortfall = shortfall,
      estimatedChange = estimatedChange,
      invalidReasons = invalidReasons(
        sendAmount = sendAmount,
        estimatedFee = estimatedFee,
        selectedRows = selectedRows,
        hasUnavailableSelection = hasUnavailableSelection,
        selectedAmount = selectedAmount,
        shortfall = shortfall
      )
    )
  }

  private fun invalidReasons(
    sendAmount: BitcoinTransactionSendAmount,
    estimatedFee: BitcoinMoney?,
    selectedRows: List<SelectedUtxoRowState>,
    hasUnavailableSelection: Boolean,
    selectedAmount: BitcoinMoney,
    shortfall: BitcoinMoney?,
  ): Set<UtxoSelectionInvalidReason> =
    buildSet {
      if (selectedRows.isEmpty()) {
        add(UtxoSelectionInvalidReason.NoUtxosSelected)
      }
      if (selectedRows.any { row -> !row.isSelectable }) {
        add(UtxoSelectionInvalidReason.ContainsIneligibleUtxos)
      }
      if (hasUnavailableSelection) {
        add(UtxoSelectionInvalidReason.ContainsUnavailableUtxos)
      }
      if (estimatedFee == null) {
        add(UtxoSelectionInvalidReason.CannotEstimateFee)
      }
      if (shortfall?.isPositive == true) {
        add(UtxoSelectionInvalidReason.BelowTarget)
      }
      // Send-all has no target amount, but the selection still has to pay the fee and leave an
      // output that isn't dust, or BDK can't build it.
      val sendAllCannotCoverFee = sendAmount == BitcoinTransactionSendAmount.SendAll &&
        selectedRows.isNotEmpty() &&
        estimatedFee != null &&
        selectedAmount <
        estimatedFee + BitcoinMoney.sats(MultisigTransactionSize.RECIPIENT_DUST_LIMIT_SATS)
      if (sendAllCannotCoverFee) {
        add(UtxoSelectionInvalidReason.BelowTarget)
      }
    }
}

/**
 * @param chainTipHeight current chain tip height, used to tell which coinbase outputs are mature.
 */
fun Utxos.toSelectableUtxos(chainTipHeight: Long): List<SelectableUtxo> =
  confirmed.map { utxo ->
    utxo.toSelectableUtxo(UtxoSelectionConfirmationStatus.Confirmed, chainTipHeight)
  } + unconfirmed.map { utxo ->
    utxo.toSelectableUtxo(UtxoSelectionConfirmationStatus.Unconfirmed, chainTipHeight)
  }

fun BdkUtxo.toSelectableUtxo(
  confirmationStatus: UtxoSelectionConfirmationStatus,
  chainTipHeight: Long,
): SelectableUtxo =
  SelectableUtxo(
    outPoint = outPoint,
    amount = BitcoinMoney.sats(txOut.value.toLong()),
    confirmationStatus = confirmationStatus,
    isSpent = isSpent,
    isImmatureCoinbase = isImmatureCoinbase(chainTipHeight)
  )

private inline fun Iterable<SelectedUtxoRowState>.sumBitcoin(
  selector: (SelectedUtxoRowState) -> BitcoinMoney,
): BitcoinMoney =
  fold(BitcoinMoney.zero()) { total, row -> total + selector(row) }

private fun BitcoinMoney.positiveDifferenceFrom(
  other: BitcoinMoney,
): BitcoinMoney =
  if (this > other) {
    this - other
  } else {
    BitcoinMoney.zero()
  }
