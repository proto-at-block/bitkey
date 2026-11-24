package build.wallet.bitcoin.metadata

import app.cash.turbine.test
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.sqldelight.inMemorySqlDriver
import build.wallet.testing.shouldBeOk
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import kotlinx.datetime.Instant

class WalletMetadataDaoImplTests : FunSpec({
  val sqlDriver = inMemorySqlDriver()

  lateinit var databaseProvider: BitkeyDatabaseProviderImpl
  lateinit var dao: WalletMetadataDao

  beforeTest {
    databaseProvider = BitkeyDatabaseProviderImpl(sqlDriver.factory)
    dao = WalletMetadataDaoImpl(databaseProvider)
  }

  test("persists account-scoped transaction notes") {
    dao.upsertTransactionNote(account1, note1).shouldBeOk()
    dao.upsertTransactionNote(account2, note2).shouldBeOk()

    dao.transactionNotes(account1).test {
      awaitItem().shouldBeOk(listOf(note1))
    }
    dao.transactionNotes(account2).test {
      awaitItem().shouldBeOk(listOf(note2))
    }
  }

  test("emits note updates as they are written") {
    dao.transactionNotes(account1).test {
      awaitItem().shouldBeOk(emptyList())

      dao.upsertTransactionNote(account1, note1).shouldBeOk()
      awaitItem().shouldBeOk(listOf(note1))

      val updated = note1.copy(note = "Coffee again", updatedAt = instant(23))
      dao.upsertTransactionNote(account1, updated).shouldBeOk()
      awaitItem().shouldBeOk(listOf(updated))

      dao.deleteTransactionNote(account1, note1.transactionId, instant(30)).shouldBeOk()
      awaitItem().shouldBeOk(emptyList())
    }
  }

  test("deletes active notes records tombstones and recreating clears tombstones") {
    val deletedNote = WalletMetadataTombstone.DeletedTransactionNote(
      transactionId = note1.transactionId,
      deletedAt = instant(20)
    )
    val recreatedNote = note1.copy(note = "Coffee again", updatedAt = instant(23))

    dao.upsertTransactionNote(account1, note1).shouldBeOk()

    dao.deleteTransactionNote(account1, note1.transactionId, deletedNote.deletedAt).shouldBeOk()

    dao.transactionNote(account1, note1.transactionId).shouldBeOk(null)
    dao.tombstones(account1).shouldBeOk(setOf(deletedNote))

    dao.upsertTransactionNote(account1, recreatedNote).shouldBeOk()

    dao.transactionNote(account1, note1.transactionId).shouldBeOk(recreatedNote)
    dao.tombstones(account1).shouldBeOk(emptySet())
  }

  test("looks up a single transaction note by account and transaction id") {
    dao.transactionNote(account1, note1.transactionId).shouldBeOk(null)

    dao.upsertTransactionNote(account1, note1).shouldBeOk()
    dao.upsertTransactionNote(account2, note2).shouldBeOk()

    dao.transactionNote(account1, note1.transactionId).shouldBeOk(note1)
    // Scoped to the account: note2 belongs to account2.
    dao.transactionNote(account1, note2.transactionId).shouldBeOk(null)
    dao.transactionNote(account2, note2.transactionId).shouldBeOk(note2)

    dao.deleteTransactionNote(account1, note1.transactionId, instant(10)).shouldBeOk()
    dao.transactionNote(account1, note1.transactionId).shouldBeOk(null)
  }
  test("persists account-scoped UTXO labels and emits updates") {
    dao.utxoLabels(account1).test {
      awaitItem().shouldBeOk(emptyList())

      dao.upsertUtxoLabel(account1, savings).shouldBeOk()
      awaitItem().shouldBeOk(listOf(savings))

      val renamed = savings.copy(name = "Long-term", updatedAt = instant(5))
      dao.upsertUtxoLabel(account1, renamed).shouldBeOk()
      awaitItem().shouldBeOk(listOf(renamed))
    }
    dao.utxoLabels(account2).test {
      awaitItem().shouldBeOk(emptyList())
    }
  }

  test("deleting a label cascades to its assignments and records a tombstone") {
    dao.upsertUtxoLabel(account1, savings).shouldBeOk()
    dao.upsertUtxoLabel(account1, kyc).shouldBeOk()
    dao.setLabelAssignments(
      account1,
      setOf(assigned(outPoint1, savings.id), assigned(outPoint1, kyc.id))
    ).shouldBeOk()

    dao.deleteUtxoLabel(account1, savings.id, instant(10)).shouldBeOk()

    dao.utxoLabels(account1).test { awaitItem().shouldBeOk(listOf(kyc)) }
    dao.labelAssignments(account1).test {
      awaitItem().shouldBeOk(listOf(assigned(outPoint1, kyc.id)))
    }
    dao.tombstones(account1).shouldBeOk(
      setOf(WalletMetadataTombstone.DeletedUtxoLabel(savings.id, instant(10)))
    )
  }

  test("deleted labels cannot be recreated or assigned") {
    dao.deleteUtxoLabel(account1, savings.id, instant(10)).shouldBeOk()

    dao.upsertUtxoLabel(account1, savings.copy(updatedAt = instant(11))).shouldBeOk()
    dao.setLabelAssignments(account1, setOf(assigned(outPoint1, savings.id))).shouldBeOk()
    dao.setUtxoLabels(account1, outPoint1, setOf(savings.id), now = instant(11))
      .shouldBeOk(SetUtxoLabelsResult.LabelNotFound(savings.id))

    dao.utxoLabels(account1).test { awaitItem().shouldBeOk(emptyList()) }
    dao.labelAssignments(account1).test { awaitItem().shouldBeOk(emptyList()) }
  }

  test("assigning labels skips only labels that were deleted") {
    dao.upsertUtxoLabel(account1, kyc).shouldBeOk()
    dao.deleteUtxoLabel(account1, savings.id, instant(10)).shouldBeOk()

    dao.setLabelAssignments(
      account1,
      setOf(assigned(outPoint1, savings.id), assigned(outPoint1, kyc.id))
    ).shouldBeOk()

    dao.labelAssignments(account1).test {
      awaitItem().shouldBeOk(listOf(assigned(outPoint1, kyc.id)))
    }
  }

  test("label assignments and label tombstones are account-scoped") {
    dao.setLabelAssignments(account1, setOf(assigned(outPoint1, savings.id))).shouldBeOk()
    dao.deleteUtxoLabel(account1, kyc.id, instant(10)).shouldBeOk()

    dao.labelAssignments(account2).test { awaitItem().shouldBeOk(emptyList()) }
    dao.tombstones(account2).shouldBeOk(emptySet())
    dao.snapshot(account2).shouldBeOk(null)
  }

  test("label assignments are registers that keep removals") {
    dao.labelAssignments(account1).test {
      awaitItem().shouldBeOk(emptyList())

      dao.setLabelAssignments(account1, setOf(assigned(outPoint1, savings.id))).shouldBeOk()
      awaitItem().shouldBeOk(listOf(assigned(outPoint1, savings.id)))

      val removed = assigned(outPoint1, savings.id).copy(isAssigned = false, updatedAt = instant(9))
      dao.setLabelAssignments(account1, setOf(removed)).shouldBeOk()
      awaitItem().shouldBeOk(listOf(removed))
    }
  }

  test("freeze states are registers that keep unfreezes") {
    dao.freezeStates(account1).test {
      awaitItem().shouldBeOk(emptyList())

      dao.setFreezeStates(account1, setOf(frozen(outPoint1))).shouldBeOk()
      awaitItem().shouldBeOk(listOf(frozen(outPoint1)))

      val unfrozen = frozen(outPoint1).copy(isFrozen = false, updatedAt = instant(9))
      dao.setFreezeStates(account1, setOf(unfrozen)).shouldBeOk()
      awaitItem().shouldBeOk(listOf(unfrozen))
    }
    dao.freezeStates(account2).test { awaitItem().shouldBeOk(emptyList()) }
  }

  context("setUtxosFrozen on an outpoint stored under another txid spelling") {
    val upper = WalletUtxoOutPoint(BitcoinTransactionId("ABCDEF"), 2u)
    val lower = WalletUtxoOutPoint(BitcoinTransactionId("abcdef"), 2u)

    test("unfreezing writes every spelling of the outpoint") {
      dao.setFreezeStates(account1, setOf(frozen(upper))).shouldBeOk()

      dao.setUtxosFrozen(account1, setOf(lower), isFrozen = false, now = instant(10)).shouldBeOk(true)

      dao.freezeStates(account1).test {
        awaitItem().shouldBeOk().shouldContainExactlyInAnyOrder(
          UtxoFreezeState(upper, isFrozen = false, updatedAt = instant(10)),
          UtxoFreezeState(lower, isFrozen = false, updatedAt = instant(10))
        )
      }
    }

    test("freezing writes the requested spelling when only another spelling is stored") {
      dao.setFreezeStates(account1, setOf(frozen(upper))).shouldBeOk()

      dao.setUtxosFrozen(account1, setOf(lower), isFrozen = true, now = instant(10)).shouldBeOk(true)

      dao.freezeStates(account1).test {
        awaitItem().shouldBeOk().shouldContainExactlyInAnyOrder(
          UtxoFreezeState(upper, isFrozen = true, updatedAt = instant(10)),
          UtxoFreezeState(lower, isFrozen = true, updatedAt = instant(10))
        )
      }
      dao.setUtxosFrozen(account1, setOf(lower), isFrozen = true, now = instant(11)).shouldBeOk(false)
    }

    test("locking then unlocking an outpoint stored only under an uppercase txid") {
      dao.setFreezeStates(account1, setOf(frozen(upper).copy(isFrozen = false))).shouldBeOk()

      dao.setUtxosFrozen(account1, setOf(lower), isFrozen = true, now = instant(10)).shouldBeOk(true)
      dao.freezeStates(account1).test {
        awaitItem().shouldBeOk().shouldContainExactlyInAnyOrder(
          UtxoFreezeState(upper, isFrozen = true, updatedAt = instant(10)),
          UtxoFreezeState(lower, isFrozen = true, updatedAt = instant(10))
        )
      }

      dao.setUtxosFrozen(account1, setOf(lower), isFrozen = false, now = instant(20)).shouldBeOk(true)
      dao.freezeStates(account1).test {
        awaitItem().shouldBeOk().shouldContainExactlyInAnyOrder(
          UtxoFreezeState(upper, isFrozen = false, updatedAt = instant(20)),
          UtxoFreezeState(lower, isFrozen = false, updatedAt = instant(20))
        )
      }
    }

    test("unfreezing reconciles a stale frozen spelling when the newest spelling is unfrozen") {
      dao.setFreezeStates(
        account1,
        setOf(
          UtxoFreezeState(lower, isFrozen = true, updatedAt = instant(1)),
          UtxoFreezeState(upper, isFrozen = false, updatedAt = instant(5))
        )
      ).shouldBeOk()

      dao.setUtxosFrozen(account1, setOf(lower), isFrozen = false, now = instant(10)).shouldBeOk(true)

      dao.freezeStates(account1).test {
        awaitItem().shouldBeOk().shouldContainExactlyInAnyOrder(
          UtxoFreezeState(upper, isFrozen = false, updatedAt = instant(10)),
          UtxoFreezeState(lower, isFrozen = false, updatedAt = instant(10))
        )
      }
    }
  }

  test("snapshot includes coin control metadata") {
    dao.snapshot(account1).shouldBeOk(null)

    dao.upsertUtxoLabel(account1, savings).shouldBeOk()
    dao.setLabelAssignments(account1, setOf(assigned(outPoint1, savings.id))).shouldBeOk()
    dao.setFreezeStates(account1, setOf(frozen(outPoint1))).shouldBeOk()

    dao.snapshot(account1).shouldBeOk(
      WalletMetadataSnapshot(
        accountId = account1,
        utxoLabels = setOf(savings),
        labelAssignments = setOf(assigned(outPoint1, savings.id)),
        freezeStates = setOf(frozen(outPoint1))
      )
    )
  }

  test("merging a remote snapshot applies coin control conflict rules") {
    dao.upsertUtxoLabel(account1, savings).shouldBeOk()
    dao.upsertUtxoLabel(account1, kyc).shouldBeOk()
    dao.setLabelAssignments(
      account1,
      setOf(assigned(outPoint1, savings.id), assigned(outPoint1, kyc.id))
    ).shouldBeOk()
    dao.setFreezeStates(account1, setOf(frozen(outPoint1))).shouldBeOk()

    val remoteUnfreeze = frozen(outPoint1).copy(isFrozen = false, updatedAt = instant(20))
    val expected = WalletMetadataSnapshot(
      accountId = account1,
      tombstones = setOf(WalletMetadataTombstone.DeletedUtxoLabel(kyc.id, instant(15))),
      utxoLabels = setOf(savings),
      labelAssignments = setOf(assigned(outPoint1, savings.id)),
      freezeStates = setOf(remoteUnfreeze)
    )

    dao.mergeSnapshot(
      WalletMetadataSnapshot(
        accountId = account1,
        tombstones = setOf(WalletMetadataTombstone.DeletedUtxoLabel(kyc.id, instant(15))),
        freezeStates = setOf(remoteUnfreeze)
      )
    ).shouldBeOk(expected)

    dao.snapshot(account1).shouldBeOk(expected)
  }

  test("clearing wallet metadata removes coin control metadata") {
    dao.upsertUtxoLabel(account1, savings).shouldBeOk()
    dao.deleteUtxoLabel(account1, kyc.id, instant(10)).shouldBeOk()
    dao.setLabelAssignments(account1, setOf(assigned(outPoint1, savings.id))).shouldBeOk()
    dao.setFreezeStates(account1, setOf(frozen(outPoint1))).shouldBeOk()

    databaseProvider.database().walletMetadataQueries.clear()

    dao.snapshot(account1).shouldBeOk(null)
  }
})

private val account1 = WalletMetadataAccountId("account-1")
private val account2 = WalletMetadataAccountId("account-2")

private val note1 = transactionNote(
  transactionId = BitcoinTransactionId("txid-1"),
  note = "Coffee",
  createdAt = instant(1),
  updatedAt = instant(2)
)
private val note2 = transactionNote(
  transactionId = BitcoinTransactionId("txid-2"),
  note = "Rent",
  createdAt = instant(3),
  updatedAt = instant(4)
)

private fun transactionNote(
  transactionId: BitcoinTransactionId,
  note: String,
  createdAt: Instant,
  updatedAt: Instant,
) = TransactionNote(
  transactionId = transactionId,
  note = note,
  createdAt = createdAt,
  updatedAt = updatedAt
)

private fun instant(offset: Long) = Instant.fromEpochSeconds(1_700_000_000 + offset)

private val outPoint1 = WalletUtxoOutPoint(BitcoinTransactionId("txid-1"), 0u)

private val savings = UtxoLabel(
  id = UtxoLabelId("label-savings"),
  name = "Savings",
  createdAt = instant(1),
  updatedAt = instant(2)
)
private val kyc = UtxoLabel(
  id = UtxoLabelId("label-kyc"),
  name = "KYC",
  inheritsToChange = false,
  createdAt = instant(1),
  updatedAt = instant(2)
)

private fun assigned(
  outPoint: WalletUtxoOutPoint,
  labelId: UtxoLabelId,
) = UtxoLabelAssignment(
  outPoint = outPoint,
  labelId = labelId,
  isAssigned = true,
  updatedAt = instant(3)
)

private fun frozen(outPoint: WalletUtxoOutPoint) =
  UtxoFreezeState(outPoint = outPoint, isFrozen = true, updatedAt = instant(3))
