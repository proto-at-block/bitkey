package build.wallet.database.adapters.bitkey

import bitkey.serialization.json.decodeFromStringResult
import build.wallet.bitkey.f8e.F8eSpendingKeyset
import build.wallet.bitkey.f8e.ChangeCommitment
import kotlinx.datetime.Instant
import build.wallet.bitkey.f8e.F8eSpendingKeysetMock
import build.wallet.bitkey.f8e.F8eSpendingKeysetPrivateWalletMock
import com.github.michaelbull.result.getOrThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json

class F8eSpendingKeysetColumnAdapterTests : FunSpec({

  val json = Json { explicitNulls = false }

  test("commitment metadata round trips") {
    val keyset = F8eSpendingKeysetPrivateWalletMock.copy(
      changeCommitment = ChangeCommitment("ab".repeat(32), 11000, 12000, 1, Instant.parse("2026-10-05T00:00:00Z"))
    )
    F8eSpendingKeysetColumnAdapter.decode(F8eSpendingKeysetColumnAdapter.encode(keyset)) shouldBe keyset
  }

  test("old stored JSON has no commitment") {
    val old = """{"keysetId":"old","spendingPublicKey":"${F8eSpendingKeysetMock.spendingPublicKey.key.dpub}"}"""
    val decoded = F8eSpendingKeysetColumnAdapter.decode(old)
    decoded.changeCommitment shouldBe null
  }

  test("encode produces JSON and decodes private wallet keyset") {
    val encoded = F8eSpendingKeysetColumnAdapter.encode(F8eSpendingKeysetPrivateWalletMock)

    json.decodeFromStringResult<F8eSpendingKeyset>(encoded)
      .getOrThrow()
      .shouldBe(F8eSpendingKeysetPrivateWalletMock)

    F8eSpendingKeysetColumnAdapter.decode(encoded).shouldBe(F8eSpendingKeysetPrivateWalletMock)
  }

  test("encode produces JSON and decodes legacy wallet keyset") {
    val encoded = F8eSpendingKeysetColumnAdapter.encode(F8eSpendingKeysetMock)

    json.decodeFromStringResult<F8eSpendingKeyset>(encoded)
      .getOrThrow()
      .shouldBe(F8eSpendingKeysetMock)

    F8eSpendingKeysetColumnAdapter.decode(encoded).shouldBe(F8eSpendingKeysetMock)
  }
})
