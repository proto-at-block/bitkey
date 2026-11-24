package build.wallet.recovery.sweep.round

import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.datetime.Instant
import okio.ByteString.Companion.encodeUtf8

class SweepRoundRetentionTests : FunSpec({
  val broadcastAt = Instant.fromEpochSeconds(1_700_000_300)

  fun outPoint(
    roundNumber: Int,
    txIndex: Int,
  ) = WalletUtxoOutPoint(
    txid = BitcoinTransactionId("round $roundNumber coin $txIndex".encodeUtf8().sha256().hex()),
    vout = 0u
  )

  /**
   * A W3 round of two transactions, spending coins no other round spends, every one signed by the
   * hardware and broadcast.
   */
  fun round(roundNumber: Int) =
    w3SweepRoundMock(numTransactions = 2, roundNumber = roundNumber, signedTransactions = 2).let { base ->
      base.copy(
        transactions = base.transactions.map { transaction ->
          transaction.copy(
            outPoint = outPoint(roundNumber, transaction.txIndex),
            txid = BitcoinTransactionId("round $roundNumber tx ${transaction.txIndex}".encodeUtf8().sha256().hex()),
            broadcastAt = broadcastAt
          )
        }
      )
    }

  fun SweepRound.coins() = transactions.map { it.outPoint }.toSet()

  val firstRound = round(roundNumber = 1)
  val lastRound = round(roundNumber = 2)
  val rounds = listOf(firstRound, lastRound)
  val allCoins = firstRound.coins() + lastRound.coins()

  test("a complete sweep is deleted: nothing left to plan and every coin spent by a confirmed transaction") {
    canDeleteSweepRounds(
      rounds = rounds,
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = allCoins
    ).shouldBe(true)
  }

  test("nothing is deleted while the last round is unconfirmed, even with nothing left to plan") {
    canDeleteSweepRounds(
      rounds = rounds,
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = allCoins - lastRound.transactions.last().outPoint
    ).shouldBe(false)
  }

  test("nothing is deleted while coins are left to plan, even with every coin spent") {
    canDeleteSweepRounds(
      rounds = rounds,
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = false,
      confirmedSpentOutPoints = allCoins
    ).shouldBe(false)
  }

  test("everything is deleted when the destination keyset changes, confirmed or not") {
    canDeleteSweepRounds(
      rounds = rounds,
      activeKeysetId = "new-active-keyset-id",
      nothingLeftToPlan = false,
      confirmedSpentOutPoints = emptySet()
    ).shouldBe(true)
  }

  test("a transaction broadcast before the app saved it holds deletion until its coin is spent") {
    // The app stopped after the broadcast went out and before broadcastAt was saved.
    val crashed = lastRound.copy(
      transactions = lastRound.transactions.map { it.copy(broadcastAt = null) }
    )

    canDeleteSweepRounds(
      rounds = listOf(firstRound, crashed),
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = firstRound.coins()
    ).shouldBe(false)

    canDeleteSweepRounds(
      rounds = listOf(firstRound, crashed),
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = allCoins
    ).shouldBe(true)
  }

  test("a round no W3 signs holds deletion even before anything is saved as broadcast") {
    // The server may broadcast a transaction it signs, so the app can't know it wasn't sent.
    val appAndServer = lastRound.copy(
      w3Round = null,
      transactions = lastRound.transactions.map { it.copy(hardwareSignature = null, broadcastAt = null) }
    )

    canDeleteSweepRounds(
      rounds = listOf(firstRound, appAndServer),
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = firstRound.coins()
    ).shouldBe(false)
  }

  test("a server-signed transaction not saved as broadcast holds deletion while its coin is unconfirmed") {
    // The rest of the round is broadcast and confirmed. The last transaction went out too, so its
    // coin is spent in the mempool, but the app stopped before saving broadcastAt.
    val appAndServer = round(roundNumber = 3).let { base ->
      base.copy(
        w3Round = null,
        transactions = base.transactions.map {
          it.copy(
            hardwareSignature = null,
            serverSignedPsbt = "server-signed-${it.txIndex}",
            broadcastAt = if (it == base.transactions.last()) null else it.broadcastAt
          )
        }
      )
    }
    val inMempool = appAndServer.transactions.last().outPoint

    canDeleteSweepRounds(
      rounds = rounds + appAndServer,
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = allCoins + appAndServer.coins() - inMempool
    ).shouldBe(false)

    canDeleteSweepRounds(
      rounds = rounds + appAndServer,
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = allCoins + appAndServer.coins()
    ).shouldBe(true)
  }

  test("a W3 transaction without its hardware signature doesn't hold deletion") {
    val unsigned = lastRound.copy(
      transactions = lastRound.transactions.map { it.copy(hardwareSignature = null, broadcastAt = null) }
    )

    canDeleteSweepRounds(
      rounds = listOf(firstRound, unsigned),
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = firstRound.coins()
    ).shouldBe(true)
  }

  test("a coin a later round moved settles the earlier transaction that never confirmed") {
    val earlierCoin = firstRound.transactions.first().outPoint
    val replanned = round(roundNumber = 3).let { base ->
      base.copy(transactions = listOf(base.transactions.first().copy(outPoint = earlierCoin)))
    }

    canDeleteSweepRounds(
      rounds = rounds + replanned,
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = allCoins
    ).shouldBe(true)
  }

  test("a replacement that confirms in place of a superseded transaction completes the sweep") {
    val stuck = lastRound.transactions.last()
    val superseded = lastRound.copy(
      transactions = lastRound.transactions.map {
        if (it == stuck) it.copy(supersededAt = broadcastAt) else it
      }
    )
    // The replacement spends the same coin, so its confirmation settles the superseded one too.
    val replacement = round(roundNumber = 3).let { base ->
      base.copy(transactions = listOf(base.transactions.first().copy(outPoint = stuck.outPoint)))
    }

    canDeleteSweepRounds(
      rounds = listOf(firstRound, superseded, replacement),
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = allCoins
    ).shouldBe(true)
    canDeleteSweepRounds(
      rounds = listOf(firstRound, superseded, replacement),
      activeKeysetId = SWEEP_DESTINATION_KEYSET_ID_MOCK,
      nothingLeftToPlan = true,
      confirmedSpentOutPoints = allCoins - stuck.outPoint
    ).shouldBe(false)
  }
})
