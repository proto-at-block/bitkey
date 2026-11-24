package build.wallet.bitcoin.metadata

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.datetime.Instant

class UtxoMetadataTests : FunSpec({
  test("outpoint round trips through BdkOutPoint") {
    val bdkOutPoint = BdkOutPoint(txid = "txid", vout = 1u)

    bdkOutPoint.toWalletUtxoOutPoint()
      .shouldBe(WalletUtxoOutPoint(BitcoinTransactionId("txid"), 1u))
    bdkOutPoint.toWalletUtxoOutPoint().toBdkOutPoint().shouldBe(bdkOutPoint)
  }

  test("label id cannot be blank") {
    shouldThrow<IllegalArgumentException> { UtxoLabelId(" ") }
  }

  test("label accepts names up to the max length") {
    label(name = "a".repeat(UtxoLabel.MAX_NAME_LENGTH)).name.length
      .shouldBe(UtxoLabel.MAX_NAME_LENGTH)
  }

  test("label rejects blank, unnormalized and overlong names") {
    listOf("", "   ", " Savings", "Savings ", "a".repeat(UtxoLabel.MAX_NAME_LENGTH + 1))
      .forEach { name ->
        shouldThrow<IllegalArgumentException> { label(name = name) }
      }
  }

  test("label rejects updatedAt before createdAt") {
    shouldThrow<IllegalArgumentException> {
      label(createdAt = Instant.fromEpochSeconds(1), updatedAt = Instant.fromEpochSeconds(0))
    }
  }

  test("label name is redacted from toString") {
    label(name = "Coinbase KYC").toString().shouldNotContain("Coinbase KYC")
  }
})

private fun label(
  name: String = "Savings",
  createdAt: Instant = Instant.fromEpochSeconds(0),
  updatedAt: Instant = createdAt,
) = UtxoLabel(
  id = UtxoLabelId("label"),
  name = name,
  createdAt = createdAt,
  updatedAt = updatedAt
)
