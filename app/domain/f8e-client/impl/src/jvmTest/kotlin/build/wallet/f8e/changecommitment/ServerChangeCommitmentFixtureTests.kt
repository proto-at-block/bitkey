package build.wallet.f8e.changecommitment

import build.wallet.bitkey.f8e.FullAccountIdMock
import build.wallet.f8e.F8eEnvironment.Development
import build.wallet.f8e.recovery.ListKeysetsF8eClientImpl
import build.wallet.f8e.recovery.PrivateMultisigRemoteKeyset
import com.github.michaelbull.result.getOrThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json

/** Fixtures match BKW-2550's server route tests; live integration belongs to BKW-2555. */
class ServerChangeCommitmentFixtureTests : FunSpec({
  fun fixture(name: String): String =
    requireNotNull(ServerChangeCommitmentFixtureTests::class.java.getResource("/change_commitment/$name.json"))
      .readText()

  val json = Json { ignoreUnknownKeys = true }

  test("server registration and replacement decode commitment metadata") {
    val request = json.decodeFromString<RegisterChangeCommitmentRequest>(fixture("registration_request"))
    val registered = json.decodeFromString<RegisterChangeCommitmentResponse>(fixture("registration_response"))
    val replaced = json.decodeFromString<RegisterChangeCommitmentResponse>(fixture("replacement_response"))
    registered.changeCommitment.root shouldBe request.root
    registered.changeCommitment.rangeStart shouldBe request.rangeStart
    registered.changeCommitment.rangeEnd shouldBe request.rangeEnd
    replaced.changeCommitment.rangeStart shouldBe 10500L
    replaced.changeCommitment.rangeEnd shouldBe 11500L
  }

  listOf("keysets_registered", "keysets_unenrolled", "keysets_older_server").forEach { name ->
    test("GET keysets reads server fixture $name") {
      val http = contractHttp(fixture(name), HttpStatusCode.OK)
      try {
        val response = ListKeysetsF8eClientImpl(ContractF8eClient(http))
          .listKeysets(Development, FullAccountIdMock).getOrThrow()
        val keyset = response.keysets.single().shouldBeInstanceOf<PrivateMultisigRemoteKeyset>()
        keyset.keysetId shouldBe response.activeKeysetId
        (keyset.changeCommitment != null) shouldBe (name == "keysets_registered")
        response.wrappedSsek shouldBe null
        response.descriptorBackups shouldBe emptyList()
      } finally { http.close() }
    }
  }
})
