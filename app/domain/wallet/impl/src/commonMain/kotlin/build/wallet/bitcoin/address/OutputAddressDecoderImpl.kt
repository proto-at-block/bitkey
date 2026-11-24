package build.wallet.bitcoin.address

import build.wallet.bdk.bindings.BdkScript
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.bdk.bdkNetworkV2
import build.wallet.bitcoin.bdk.toBdkV2Script
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logWarn
import uniffi.bdk.Address

@BitkeyInject(AppScope::class)
class OutputAddressDecoderImpl : OutputAddressDecoder {
  override fun decode(
    script: BdkScript,
    network: BitcoinNetworkType,
  ): BitcoinAddress? {
    // BDK/uniffi FFI calls throw generic exceptions without specific subtypes
    @Suppress("TooGenericExceptionCaught")
    return try {
      BitcoinAddress(Address.fromScript(script.toBdkV2Script(), network.bdkNetworkV2).toString())
    } catch (e: Exception) {
      logWarn(throwable = e) { "Failed to decode an address from an output script" }
      null
    }
  }
}
