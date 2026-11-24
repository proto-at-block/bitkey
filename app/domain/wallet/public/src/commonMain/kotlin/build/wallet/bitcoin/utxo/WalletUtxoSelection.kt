package build.wallet.bitcoin.utxo

/**
 * Maps the wallet's UTXOs to [SelectableUtxo]s for manual selection, carrying each UTXO's freeze
 * state so frozen UTXOs are ineligible.
 */
fun WalletUtxos.toSelectableUtxos(chainTipHeight: Long): List<SelectableUtxo> =
  confirmed.map { it.toSelectableUtxo(UtxoSelectionConfirmationStatus.Confirmed, chainTipHeight) } +
    unconfirmed.map {
      it.toSelectableUtxo(UtxoSelectionConfirmationStatus.Unconfirmed, chainTipHeight)
    }

fun WalletUtxo.toSelectableUtxo(
  confirmationStatus: UtxoSelectionConfirmationStatus,
  chainTipHeight: Long,
): SelectableUtxo =
  utxo.toSelectableUtxo(confirmationStatus, chainTipHeight).copy(isFrozen = isFrozen)
