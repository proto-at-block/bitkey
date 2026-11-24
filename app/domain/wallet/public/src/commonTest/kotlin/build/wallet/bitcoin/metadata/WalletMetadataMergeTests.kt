package build.wallet.bitcoin.metadata

import build.wallet.bitcoin.transactions.BitcoinTransactionId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.checkAll
import kotlinx.datetime.Instant

class WalletMetadataMergeTests : FunSpec({
  val accountId = WalletMetadataAccountId("account")
  val outPoint = WalletUtxoOutPoint(BitcoinTransactionId("a".repeat(64)), 0u)
  val labelId = UtxoLabelId("savings")

  fun epochSeconds(seconds: Long) = Instant.fromEpochSeconds(seconds)

  fun label(
    updatedAt: Long,
    name: String = "Savings",
  ) = UtxoLabel(id = labelId, name = name, createdAt = epochSeconds(0), updatedAt = epochSeconds(updatedAt))

  fun snapshot(
    utxoLabels: Set<UtxoLabel> = emptySet(),
    labelAssignments: Set<UtxoLabelAssignment> = emptySet(),
    freezeStates: Set<UtxoFreezeState> = emptySet(),
    tombstones: Set<WalletMetadataTombstone> = emptySet(),
  ) = WalletMetadataSnapshot(
    accountId = accountId,
    utxoLabels = utxoLabels,
    labelAssignments = labelAssignments,
    freezeStates = freezeStates,
    tombstones = tombstones
  )

  test("newer label edit wins") {
    val merged = mergeWalletMetadataSnapshots(
      snapshot(utxoLabels = setOf(label(updatedAt = 1, name = "Savings"))),
      snapshot(utxoLabels = setOf(label(updatedAt = 2, name = "Long-term")))
    )

    merged?.utxoLabels.shouldContainExactly(label(updatedAt = 2, name = "Long-term"))
  }

  test("deleted label wins over a newer edit and cascades to its assignments") {
    val merged = mergeWalletMetadataSnapshots(
      snapshot(
        utxoLabels = setOf(label(updatedAt = 5)),
        labelAssignments = setOf(UtxoLabelAssignment(outPoint, labelId, true, epochSeconds(5)))
      ),
      snapshot(tombstones = setOf(WalletMetadataTombstone.DeletedUtxoLabel(labelId, epochSeconds(1))))
    )

    merged?.utxoLabels.shouldBeEmpty()
    merged?.labelAssignments.shouldBeEmpty()
    merged?.tombstones.shouldContainExactly(WalletMetadataTombstone.DeletedUtxoLabel(labelId, epochSeconds(1)))
  }

  test("newer assignment wins and removal is kept as a register") {
    val merged = mergeWalletMetadataSnapshots(
      snapshot(labelAssignments = setOf(UtxoLabelAssignment(outPoint, labelId, true, epochSeconds(1)))),
      snapshot(labelAssignments = setOf(UtxoLabelAssignment(outPoint, labelId, false, epochSeconds(2))))
    )

    merged?.labelAssignments.shouldContainExactly(
      UtxoLabelAssignment(outPoint, labelId, false, epochSeconds(2))
    )
  }

  test("assignment tie favors unassigned") {
    val merged = mergeWalletMetadataSnapshots(
      snapshot(labelAssignments = setOf(UtxoLabelAssignment(outPoint, labelId, true, epochSeconds(1)))),
      snapshot(labelAssignments = setOf(UtxoLabelAssignment(outPoint, labelId, false, epochSeconds(1))))
    )

    merged?.labelAssignments.shouldContainExactly(
      UtxoLabelAssignment(outPoint, labelId, false, epochSeconds(1))
    )
  }

  test("newer freeze state wins") {
    val merged = mergeWalletMetadataSnapshots(
      snapshot(freezeStates = setOf(UtxoFreezeState(outPoint, true, epochSeconds(1)))),
      snapshot(freezeStates = setOf(UtxoFreezeState(outPoint, false, epochSeconds(2))))
    )

    merged?.freezeStates.shouldContainExactly(UtxoFreezeState(outPoint, false, epochSeconds(2)))
  }

  test("freeze state tie favors frozen") {
    val merged = mergeWalletMetadataSnapshots(
      snapshot(freezeStates = setOf(UtxoFreezeState(outPoint, false, epochSeconds(1)))),
      snapshot(freezeStates = setOf(UtxoFreezeState(outPoint, true, epochSeconds(1))))
    )

    merged?.freezeStates.shouldContainExactly(UtxoFreezeState(outPoint, true, epochSeconds(1)))
  }

  test("updatedAt reflects the newest coin control record") {
    val merged = mergeWalletMetadataSnapshots(
      snapshot(utxoLabels = setOf(label(updatedAt = 1))),
      snapshot(freezeStates = setOf(UtxoFreezeState(outPoint, true, epochSeconds(7))))
    )

    merged?.updatedAt.shouldBe(epochSeconds(7))
  }

  test("merge is commutative, associative and idempotent") {
    val snapshots = snapshotArb(accountId)

    checkAll(snapshots, snapshots, snapshots) { a, b, c ->
      mergeWalletMetadataSnapshots(a, b).shouldBe(mergeWalletMetadataSnapshots(b, a))

      mergeWalletMetadataSnapshots(mergeWalletMetadataSnapshots(a, b), c)
        .shouldBe(mergeWalletMetadataSnapshots(a, mergeWalletMetadataSnapshots(b, c)))

      val normalized = mergeWalletMetadataSnapshots(a, null)
      mergeWalletMetadataSnapshots(normalized, normalized).shouldBe(normalized)
    }
  }
})

/**
 * Generates snapshots over a deliberately small key space so records frequently collide on
 * the same transaction, label, and outpoint, exercising every conflict rule.
 */
private fun snapshotArb(accountId: WalletMetadataAccountId): Arb<WalletMetadataSnapshot> =
  arbitrary { randomSource ->
    val random = randomSource.random
    val txids = listOf("a", "b").map { BitcoinTransactionId(it.repeat(64)) }
    val outPoints = txids.flatMap { txid -> listOf(0u, 1u).map { WalletUtxoOutPoint(txid, it) } }
    val labelIds = listOf("savings", "kyc").map(::UtxoLabelId)

    fun instant() = Instant.fromEpochSeconds(random.nextLong(0, 4))

    fun <T> records(build: () -> T): Set<T> = List(random.nextInt(0, 4)) { build() }.toSet()

    WalletMetadataSnapshot(
      accountId = accountId,
      transactionNotes = records {
        val createdAt = instant()
        TransactionNote(
          transactionId = txids.random(random),
          note = listOf("rent", "laptop").random(random),
          createdAt = createdAt,
          updatedAt = maxOf(createdAt, instant())
        )
      },
      tombstones = records {
        if (random.nextBoolean()) {
          WalletMetadataTombstone.DeletedTransactionNote(txids.random(random), instant())
        } else {
          WalletMetadataTombstone.DeletedUtxoLabel(labelIds.random(random), instant())
        }
      },
      utxoLabels = records {
        val createdAt = instant()
        UtxoLabel(
          id = labelIds.random(random),
          name = listOf("Savings", "Non-KYC").random(random),
          inheritsToChange = random.nextBoolean(),
          createdAt = createdAt,
          updatedAt = maxOf(createdAt, instant())
        )
      },
      labelAssignments = records {
        UtxoLabelAssignment(
          outPoint = outPoints.random(random),
          labelId = labelIds.random(random),
          isAssigned = random.nextBoolean(),
          updatedAt = instant()
        )
      },
      freezeStates = records {
        UtxoFreezeState(
          outPoint = outPoints.random(random),
          isFrozen = random.nextBoolean(),
          updatedAt = instant()
        )
      }
    )
  }
