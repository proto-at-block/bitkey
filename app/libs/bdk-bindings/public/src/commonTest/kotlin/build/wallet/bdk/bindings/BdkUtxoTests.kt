package build.wallet.bdk.bindings

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe

class BdkUtxoTests : FunSpec({
  val script = object : BdkScript {
    override val rawOutputScript: List<UByte> = emptyList()
  }
  val utxo = BdkUtxo(
    outPoint = BdkOutPoint(txid = "txid", vout = 0u),
    txOut = BdkTxOut(value = 1u, scriptPubkey = script),
    isSpent = false,
    isCoinbase = true,
    confirmationHeight = 800
  )

  test("coinbase output is immature until it has 100 confirmations") {
    // At the tip it has 1 confirmation.
    utxo.isImmatureCoinbase(chainTipHeight = 800).shouldBeTrue()
    utxo.isImmatureCoinbase(chainTipHeight = 898).shouldBeTrue()
    utxo.isImmatureCoinbase(chainTipHeight = 899).shouldBeFalse()
    utxo.isImmatureCoinbase(chainTipHeight = 1_000).shouldBeFalse()
  }

  test("unconfirmed coinbase output is immature") {
    utxo.copy(confirmationHeight = null).isImmatureCoinbase(chainTipHeight = 1_000).shouldBeTrue()
  }

  test("non-coinbase output is never immature") {
    val regular = utxo.copy(isCoinbase = false)

    regular.isImmatureCoinbase(chainTipHeight = 800).shouldBeFalse()
    regular.copy(confirmationHeight = null).isImmatureCoinbase(chainTipHeight = 800).shouldBeFalse()
  }

  test("interop constructor defaults to a non-coinbase output") {
    val interopUtxo = BdkUtxo(outPoint = utxo.outPoint, txOut = utxo.txOut, isSpent = false)

    interopUtxo.isCoinbase.shouldBeFalse()
    interopUtxo.confirmationHeight.shouldBe(null)
  }
})
