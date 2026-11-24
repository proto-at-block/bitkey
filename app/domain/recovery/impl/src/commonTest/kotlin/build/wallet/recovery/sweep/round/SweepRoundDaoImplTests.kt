package build.wallet.recovery.sweep.round

import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.db.DbError
import build.wallet.sqldelight.inMemorySqlDriver
import build.wallet.testing.shouldBeErrOfType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.Instant
import okio.ByteString.Companion.encodeUtf8

class SweepRoundDaoImplTests : FunSpec({
  val sqlDriver = inMemorySqlDriver()
  lateinit var dao: SweepRoundDao

  val round = w3SweepRoundMock(numTransactions = 3, signedTransactions = 1)
  val otherSweep = SweepId("other-sweep-id")

  beforeTest {
    dao = SweepRoundDaoImpl(BitkeyDatabaseProviderImpl(sqlDriver.factory))
  }

  test("a saved round reads back whole") {
    dao.saveRound(round).value

    dao.getLatestRound(SweepIdMock).value.shouldBe(round)
    dao.getRounds(SweepIdMock).value.shouldBe(listOf(round))
  }

  test("a sweep without rounds has no latest round") {
    dao.getLatestRound(SweepId("missing")).value.shouldBeNull()
  }

  test("a round no W3 signs reads back without W3 progress") {
    val noTapRound = round.copy(w3Round = null)
    dao.saveRound(noTapRound).value

    dao.getLatestRound(SweepIdMock).value.shouldBe(noTapRound)
  }

  test("the latest round is the one with the highest number") {
    val second = w3SweepRoundMock(numTransactions = 2, roundNumber = 2)
    dao.saveRound(second).value
    dao.saveRound(round).value

    dao.getLatestRound(SweepIdMock).value.shouldBe(second)
    dao.getRounds(SweepIdMock).value.map { it.roundNumber }.shouldBe(listOf(1, 2))
  }

  test("saving a round that's already saved fails and keeps the saved progress") {
    dao.saveRound(round).value
    dao.saveHardwareSignatures(SweepIdMock, 1, mapOf(1 to sweepHardwareSignatureMock(1))).value

    dao.saveRound(round).isErr.shouldBe(true)

    dao.getLatestRound(SweepIdMock).value?.transactions?.get(1)?.hardwareSignature
      .shouldBe(sweepHardwareSignatureMock(1))
  }

  test("a deleted round can be built again") {
    val rebuilt = w3SweepRoundMock(numTransactions = 2, payload = "rebuilt".encodeUtf8())
    dao.saveRound(round).value

    dao.deleteRound(SweepIdMock, 1).value
    dao.saveRound(rebuilt).value

    dao.getRounds(SweepIdMock).value.shouldBe(listOf(rebuilt))
  }

  test("W3 upload progress is saved") {
    dao.saveRound(round).value

    dao.setW3Progress(
      sweepId = SweepIdMock,
      roundNumber = 1,
      uploadStarted = true,
      chunksAcknowledged = 1,
      approvalRequested = true
    ).value

    dao.getLatestRound(SweepIdMock).value?.w3Round.shouldBe(
      round.w3Round?.copy(uploadStarted = true, chunksAcknowledged = 1, approvalRequested = true)
    )
  }

  test("W3 progress past the payload's chunks fails and keeps the round readable") {
    dao.saveRound(round).value
    val totalChunks = checkNotNull(round.w3Round).totalChunks

    dao.setW3Progress(
      sweepId = SweepIdMock,
      roundNumber = 1,
      uploadStarted = true,
      chunksAcknowledged = totalChunks + 1,
      approvalRequested = false
    ).shouldBeErrOfType<DbError>()

    dao.getLatestRound(SweepIdMock).value.shouldBe(round)
  }

  test("signatures, server PSBTs and broadcasts are saved per transaction") {
    val broadcastAt = Instant.fromEpochSeconds(1_700_000_200)
    dao.saveRound(round).value

    dao.saveHardwareSignatures(
      sweepId = SweepIdMock,
      roundNumber = 1,
      signatures = mapOf(1 to sweepHardwareSignatureMock(1), 2 to sweepHardwareSignatureMock(2))
    ).value
    dao.saveServerSignedPsbts(SweepIdMock, 1, mapOf(0 to "server-signed-0")).value
    dao.setBroadcast(SweepIdMock, 1, 0, broadcastAt).value

    val saved = dao.getLatestRound(SweepIdMock).value
    saved?.hasAllHardwareSignatures.shouldBe(true)
    saved?.transactions?.map { it.serverSignedPsbt }.shouldBe(listOf("server-signed-0", null, null))
    saved?.transactions?.map { it.broadcastAt }.shouldBe(listOf(broadcastAt, null, null))
  }

  test("deleting a sweep deletes its rounds and no other sweep's") {
    val other = w3SweepRoundMock(numTransactions = 2, sweepId = otherSweep)
    dao.saveRound(round).value
    dao.saveRound(w3SweepRoundMock(numTransactions = 2, roundNumber = 2)).value
    dao.saveRound(other).value

    dao.deleteSweep(SweepIdMock).value

    dao.getRounds(SweepIdMock).value.shouldBeEmpty()
    dao.getRounds(otherSweep).value.shouldBe(listOf(other))
  }

  test("a superseded transaction is saved as superseded and keeps its broadcast time") {
    val broadcastAt = Instant.fromEpochSeconds(1_700_000_200)
    val supersededAt = Instant.fromEpochSeconds(1_701_300_000)
    dao.saveRound(round).value
    dao.setBroadcast(SweepIdMock, 1, 1, broadcastAt).value

    dao.setSuperseded(SweepIdMock, 1, 1, supersededAt).value

    val saved = dao.getLatestRound(SweepIdMock).value
    saved?.transactions?.map { it.supersededAt }.shouldBe(listOf(null, supersededAt, null))
    saved?.transactions?.map { it.broadcastAt }.shouldBe(listOf(null, broadcastAt, null))
  }
})
