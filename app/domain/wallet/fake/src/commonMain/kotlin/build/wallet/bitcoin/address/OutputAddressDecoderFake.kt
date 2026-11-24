package build.wallet.bitcoin.address

import build.wallet.bdk.bindings.BdkScript
import build.wallet.bitcoin.BitcoinNetworkType

/**
 * Decodes the scripts in [addresses], and returns `null` for any other script.
 */
class OutputAddressDecoderFake : OutputAddressDecoder {
  val addresses = mutableMapOf<List<UByte>, BitcoinAddress>()

  override fun decode(
    script: BdkScript,
    network: BitcoinNetworkType,
  ): BitcoinAddress? = addresses[script.rawOutputScript]

  fun reset() {
    addresses.clear()
  }
}
