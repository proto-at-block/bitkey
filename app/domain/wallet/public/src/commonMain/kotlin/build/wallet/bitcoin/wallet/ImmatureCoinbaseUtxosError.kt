package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.BdkOutPoint

/**
 * A [CoinSelectionStrategy.ManuallySelected] selection includes coinbase outputs that haven't
 * reached maturity. The network rejects spends of them, so no PSBT is built.
 *
 * The message deliberately leaves out [outPoints] because errors get logged.
 *
 * @property outPoints the selected immature coinbase outputs.
 */
class ImmatureCoinbaseUtxosError(
  val outPoints: Set<BdkOutPoint>,
) : Error("Selected UTXOs include immature coinbase outputs.")
