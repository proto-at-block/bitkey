package build.wallet.bitcoin.address

import build.wallet.bdk.bindings.BdkScript
import build.wallet.bitcoin.BitcoinNetworkType

/**
 * Finds the address a transaction output pays to, such as the address a coin was received at.
 */
interface OutputAddressDecoder {
  /**
   * @return the address [script] pays to on [network], or `null` when the script isn't a standard
   * address.
   */
  fun decode(
    script: BdkScript,
    network: BitcoinNetworkType,
  ): BitcoinAddress?
}
