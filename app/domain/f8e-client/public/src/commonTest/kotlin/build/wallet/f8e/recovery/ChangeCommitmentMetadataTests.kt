package build.wallet.f8e.recovery

import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.spending.PrivateSpendingKeysetMock
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentRequest
import build.wallet.f8e.changecommitment.RegisterChangeCommitmentResponse
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class ChangeCommitmentMetadataTests : FunSpec({
  val json = Json { ignoreUnknownKeys = true }
  val root = "ab".repeat(32)
  val commitment = """{"root":"$root","range_start":900,"range_end":1100,"leaf_version":1,"registered_at":"2026-10-05T00:00:00Z"}"""
  val base = """"keyset_id":"${PrivateSpendingKeysetMock.f8eSpendingKeyset.keysetId}","network":"bitcoin-mainnet","app_pub":"app","hardware_pub":"hw","server_pub":"server""""

  test("older responses keep commitment absent") {
    val remote = json.decodeFromString<RemoteKeyset>("{$base}")
      .shouldBeInstanceOf<PrivateMultisigRemoteKeyset>()
    remote.changeCommitment shouldBe null
  }

  listOf("null", "0", "10000", "-1", "2147483648", "\"future-policy\"").forEach { policy ->
    test("server-only index policy $policy is ignored in keyset and registration responses") {
      val withoutPolicy = json.decodeFromString<RemoteKeyset>("""{$base,"change_commitment":$commitment}""")
      json.decodeFromString<RemoteKeyset>("""{$base,"max_change_index":$policy,"change_commitment":$commitment}""") shouldBe withoutPolicy
      val response = json.decodeFromString<RegisterChangeCommitmentResponse>("""{"change_commitment":$commitment,"max_change_index":$policy}""")
      response shouldBe json.decodeFromString<RegisterChangeCommitmentResponse>("""{"change_commitment":$commitment}""")
    }
  }

  test("refresh and root replacement preserve keys without client policy metadata") {
    val remote = json.decodeFromString<RemoteKeyset>("{$base,\"change_commitment\":$commitment}")
      .shouldBeInstanceOf<PrivateMultisigRemoteKeyset>()
    val local = remote.updateMetadata(PrivateSpendingKeysetMock)
    local.appKey shouldBe PrivateSpendingKeysetMock.appKey
    local.hardwareKey shouldBe PrivateSpendingKeysetMock.hardwareKey
    local.f8eSpendingKeyset.privateWalletRootXpub shouldBe PrivateSpendingKeysetMock.f8eSpendingKeyset.privateWalletRootXpub
    local.f8eSpendingKeyset.changeCommitment shouldBe remote.changeCommitment
    remote.copy(changeCommitment = null)
      .updateMetadata(local).f8eSpendingKeyset.changeCommitment shouldBe null
  }

  test("range end supports the full exclusive non-hardened boundary") {
    val request = RegisterChangeCommitmentRequest(root, 2147483647L, 2147483648L, 1)
    json.encodeToString(request) shouldBe
      """{"root":"$root","range_start":2147483647,"range_end":2147483648,"leaf_version":1}"""
  }

  test("malformed commitment metadata and unsupported versions fail decoding") {
    listOf(
      commitment.replace(root, "bad-root"),
      commitment.replace("\"leaf_version\":1", "\"leaf_version\":2"),
      commitment.replace("\"range_start\":900", "\"range_start\":1100"),
      commitment.replace("\"range_end\":1100", "\"range_end\":2147483649")
    ).forEach { malformed -> shouldThrowAny { json.decodeFromString<ChangeCommitment>(malformed) } }
    shouldThrowAny { json.decodeFromString<RegisterChangeCommitmentResponse>("{}") }
  }
})
