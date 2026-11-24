package build.wallet.statemachine.coincontrol

import build.wallet.bitcoin.address.BitcoinAddress
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.bitcoin.utxo.WalletUtxo
import build.wallet.money.Money
import build.wallet.money.formatter.MoneyDisplayFormatter
import build.wallet.time.DateTimeFormatter
import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * Builds the [CoinRowModel] for a wallet UTXO.
 *
 * @param address the address the coin was received at. Without one, the row is titled by the
 * coin's transaction and output instead.
 * @param fiatAmount the coin's amount in the customer's fiat currency, or `null` when there's no
 * exchange rate.
 */
fun WalletUtxo.toCoinRowModel(
  address: BitcoinAddress?,
  fiatAmount: Money?,
  moneyDisplayFormatter: MoneyDisplayFormatter,
  dateTimeFormatter: DateTimeFormatter,
  timeZone: TimeZone,
  selection: CoinRowSelectionModel? = null,
  onClick: (() -> Unit)? = null,
  onShowDetails: (() -> Unit)? = null,
): CoinRowModel {
  val confirmationStatus = sourceTransaction?.confirmationStatus
  val bitcoinAmountText = moneyDisplayFormatter.format(amount)
  return CoinRowModel(
    id = "${outPoint.txid.value}:${outPoint.vout}",
    titleText = address?.truncatedAddress()
      ?: outPoint.txid.value.let { "${it.take(4)}...${it.takeLast(4)}:${outPoint.vout}" },
    detailText = when (confirmationStatus) {
      is Confirmed -> dateTimeFormatter.shortDateWithTime(
        confirmationStatus.blockTime.timestamp.toLocalDateTime(timeZone)
      )
      // Confirmed, but without the transaction there's no time to show.
      else -> if (utxo.confirmationHeight != null) "Confirmed" else "Pending"
    },
    amountText = fiatAmount?.let(moneyDisplayFormatter::format) ?: bitcoinAmountText,
    secondaryAmountText = bitcoinAmountText.takeIf { fiatAmount != null },
    labelNames = labels.map { it.name }.toImmutableList(),
    isFrozen = isFrozen,
    selection = selection,
    onClick = onClick,
    onShowDetails = onShowDetails
  )
}
