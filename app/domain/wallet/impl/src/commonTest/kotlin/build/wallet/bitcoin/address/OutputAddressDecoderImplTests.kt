package build.wallet.bitcoin.address

import build.wallet.bdk.bindings.BdkScript
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.bdk.bdkNetworkV2
import build.wallet.bitcoin.bdk.toBdkScript
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import uniffi.bdk.Address

class OutputAddressDecoderImplTests : FunSpec({
  val decoder = OutputAddressDecoderImpl()

  test("decodes the address a P2WSH output pays to") {
    val address = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3"

    decoder.decode(scriptOf(address, BitcoinNetworkType.BITCOIN), BitcoinNetworkType.BITCOIN)
      .shouldBe(BitcoinAddress(address))
  }

  test("encodes the address for the given network") {
    val script = scriptOf(
      "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3",
      BitcoinNetworkType.BITCOIN
    )

    decoder.decode(script, BitcoinNetworkType.SIGNET)
      .shouldBe(
        BitcoinAddress("tb1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3q0sl5k7")
      )
  }

  test("returns null for a script that isn't an address") {
    val opReturn = object : BdkScript {
      override val rawOutputScript: List<UByte> = listOf(0x6au, 0x01u, 0x00u)
    }

    decoder.decode(opReturn, BitcoinNetworkType.BITCOIN).shouldBeNull()
  }
})

private fun scriptOf(
  address: String,
  network: BitcoinNetworkType,
): BdkScript = Address(address, network.bdkNetworkV2).scriptPubkey().toBdkScript()
