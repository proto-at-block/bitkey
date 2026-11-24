package build.wallet.bdk.bindings

import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import uniffi.bdk.ElectrumClient

/**
 * BDK 2 implementation of [BdkBlockchainFactory] that creates [BdkBlockchainImpl]
 * instances backed by [ElectrumClient] from Gobley/UniFFI bindings.
 */
@BitkeyInject(AppScope::class)
public class BdkBlockchainFactoryImpl : BdkBlockchainFactory {
  override fun blockchainBlocking(config: BdkBlockchainConfig): BdkResult<BdkBlockchain> {
    return when (config) {
      is BdkBlockchainConfig.Electrum -> {
        runCatchingElectrum {
          val electrumClient = ElectrumClient(
            url = config.config.url,
            socks5 = config.config.socks5,
            timeoutSecs = config.config.timeout?.coerceAtMost(UByte.MAX_VALUE.toUInt())?.toUByte(),
            retry = config.config.retry.coerceIn(0, UByte.MAX_VALUE.toInt()).toUByte(),
            validateDomain = config.config.validateDomain
          )
          BdkBlockchainImpl(BdkElectrumClientImpl(electrumClient))
        }
      }
    }
  }
}
