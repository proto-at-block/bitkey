package build.wallet.bitcoin.metadata

import app.cash.turbine.test
import bitkey.recovery.WalletMetadataServerBackupServiceFake
import build.wallet.account.AccountServiceFake
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.transactions.BitcoinTransactionFake
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitcoin.transactions.BitcoinTransactionReceive
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.utxo.WalletUtxo
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.turbines
import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.platform.random.UuidGeneratorFake
import build.wallet.sqldelight.inMemorySqlDriver
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import build.wallet.time.ClockFake
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getError
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.milliseconds

class UtxoMetadataServiceImplTests : FunSpec({
  val sqlDriver = inMemorySqlDriver()
  val clock = ClockFake(now = instant(0))
  val accountService = AccountServiceFake()
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val walletMetadataServerBackupService = WalletMetadataServerBackupServiceFake()
  val uuidGenerator = UuidGeneratorFake()

  lateinit var databaseProvider: BitkeyDatabaseProviderImpl
  lateinit var walletMetadataDao: WalletMetadataDao
  lateinit var service: UtxoMetadataService

  val activeWallet = SpendingWalletMock(turbines::create, identifier = keysetId)
  val otherWallet = SpendingWalletMock(turbines::create, identifier = "other-keyset")

  beforeTest {
    databaseProvider = BitkeyDatabaseProviderImpl(sqlDriver.factory)
    walletMetadataDao = WalletMetadataDaoImpl(databaseProvider)
    service = UtxoMetadataServiceImpl(
      accountService = accountService,
      bitcoinWalletService = bitcoinWalletService,
      walletMetadataDao = walletMetadataDao,
      walletMetadataServerBackupService = walletMetadataServerBackupService,
      uuidGenerator = uuidGenerator,
      clock = clock
    )
    walletMetadataServerBackupService.reset()
    bitcoinWalletService.reset()
    uuidGenerator.reset()
    accountService.reset()
    accountService.setActiveAccount(FullAccountMock)
    clock.now = instant(0)
    activeWallet.reset()
    activeWallet.unspentOutputsFlow.value = listOf(confirmedUtxo, unconfirmedUtxo)
    activeWallet.transactionsFlow.value = listOf(confirmedTransaction, BitcoinTransactionFake)
    otherWallet.reset()
  }

  test("creates renames and deletes labels, emitting them in creation order") {
    val savings = service.createLabel(name = " Savings ").shouldBeOk()
    savings.shouldBe(
      UtxoLabel(
        id = UtxoLabelId("uuid-0"),
        name = "Savings",
        inheritsToChange = true,
        createdAt = instant(0),
        updatedAt = instant(0)
      )
    )
    clock.now = instant(1)
    val spending = service.createLabel(name = "Spending").shouldBeOk()

    clock.now = instant(2)
    val renamed = service.updateLabel(
      labelId = savings.id,
      name = "Cold storage",
      inheritsToChange = false
    ).shouldBeOk()
    renamed.shouldBe(
      savings.copy(name = "Cold storage", inheritsToChange = false, updatedAt = instant(2))
    )
    service.labels().first().shouldBeOk(listOf(renamed, spending))

    service.deleteLabel(savings.id).shouldBeOk()
    service.labels().first().shouldBeOk(listOf(spending))
    walletMetadataServerBackupService.requestBackupCalls.shouldBe(List(4) { accountId })
  }

  test("deleting an unknown label is a no-op") {
    service.deleteLabel(UtxoLabelId("missing")).shouldBeOk()

    walletMetadataDao.tombstones(accountId).shouldBeOk().shouldBeEmpty()
    walletMetadataServerBackupService.requestBackupCalls.shouldBeEmpty()
  }

  test("edits succeed when requesting a backup fails") {
    walletMetadataServerBackupService.requestBackupResult = Err(Error("backup unavailable"))

    val savings = service.createLabel(name = "Savings").shouldBeOk()

    service.labels().first().shouldBeOk(listOf(savings))
  }

  test("rejects invalid label names") {
    service.createLabel(name = "   ")
      .shouldBeErrOfType<UtxoMetadataServiceError.InvalidLabel>()
    service.createLabel(name = "a".repeat(UtxoLabel.MAX_NAME_LENGTH + 1))
      .shouldBeErrOfType<UtxoMetadataServiceError.InvalidLabel>()

    service.labels().first().shouldBeOk(emptyList())
    walletMetadataServerBackupService.requestBackupCalls.shouldBeEmpty()
  }

  test("updating an unknown label fails") {
    val missingId = UtxoLabelId("missing")

    service.updateLabel(labelId = missingId, name = "Savings", inheritsToChange = true)
      .shouldBeErr(UtxoMetadataServiceError.LabelNotFound(missingId))
  }

  test("creating a label with another label's name fails, ignoring case and whitespace") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    walletMetadataServerBackupService.reset()

    service.createLabel(name = "  sAVINGS ")
      .shouldBeErr(UtxoMetadataServiceError.DuplicateLabelName(savings.id))

    service.labels().first().shouldBeOk(listOf(savings))
    walletMetadataServerBackupService.requestBackupCalls.shouldBeEmpty()
  }

  test("renaming a label to another label's name fails without writing anything") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    val spending = service.createLabel(name = "Spending").shouldBeOk()
    walletMetadataServerBackupService.reset()

    service.updateLabel(labelId = spending.id, name = "SAVINGS", inheritsToChange = false)
      .shouldBeErr(UtxoMetadataServiceError.DuplicateLabelName(savings.id))

    service.labels().first().shouldBeOk(listOf(savings, spending))
    walletMetadataServerBackupService.requestBackupCalls.shouldBeEmpty()
  }

  test("renaming a label to its own name in a different case succeeds") {
    val savings = service.createLabel(name = "savings").shouldBeOk()

    clock.now = instant(1)
    val renamed = service.updateLabel(savings.id, name = "Savings", inheritsToChange = true)
      .shouldBeOk()

    renamed.shouldBe(savings.copy(name = "Savings", updatedAt = instant(1)))
    service.labels().first().shouldBeOk(listOf(renamed))
  }

  test("concurrent creates with the same name let exactly one through") {
    // Every create is queued on the database before the first one commits, so a check that ran
    // outside the insert's transaction would let several through.
    val results = coroutineScope {
      List(8) { index ->
        async {
          service.createLabel(name = if (index % 2 == 0) "Savings" else "savings")
        }
      }.awaitAll()
    }

    val created = results.mapNotNull { it.get() }
    created.size.shouldBe(1)
    results.mapNotNull { it.getError() }
      .shouldBe(List(7) { UtxoMetadataServiceError.DuplicateLabelName(created.single().id) })
    service.labels().first().shouldBeOk(created)
  }

  test("labels with the same name merged in by a sync are kept and stay editable") {
    val local = service.createLabel(name = "Savings").shouldBeOk()
    val remote = UtxoLabel(
      id = UtxoLabelId("remote"),
      name = "savings",
      createdAt = instant(1),
      updatedAt = instant(1)
    )
    walletMetadataDao.mergeSnapshot(
      WalletMetadataSnapshot(accountId = accountId, utxoLabels = setOf(remote))
    ).shouldBeOk()
    service.labels().first().shouldBeOk(listOf(local, remote))

    clock.now = instant(2)
    service.updateLabel(labelId = remote.id, name = "Savings", inheritsToChange = false)
      .shouldBeOk()
      .shouldBe(remote.copy(name = "Savings", inheritsToChange = false, updatedAt = instant(2)))
    service.createLabel(name = "SAVINGS")
      .shouldBeErr(UtxoMetadataServiceError.DuplicateLabelName(local.id))
  }

  test("a corrupt label row doesn't block creating or renaming other labels") {
    databaseProvider.database().walletMetadataQueries.upsertUtxoLabel(
      accountId = accountId,
      labelId = UtxoLabelId("corrupt"),
      name = " Savings ",
      inheritsToChange = true,
      createdAt = instant(0),
      updatedAt = instant(0)
    )

    val savings = service.createLabel(name = "Savings").shouldBeOk()
    service.updateLabel(savings.id, name = "Cold storage", inheritsToChange = true).shouldBeOk()
    service.createLabel(name = "cold STORAGE")
      .shouldBeErr(UtxoMetadataServiceError.DuplicateLabelName(savings.id))
  }

  test("setLabels replaces the labels on a UTXO, recording removals as unassigned") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    val nonKyc = service.createLabel(name = "Non-KYC").shouldBeOk()

    service.setLabels(outPoint, setOf(savings.id, nonKyc.id)).shouldBeOk()
    clock.now = instant(1)
    service.setLabels(outPoint, setOf(nonKyc.id)).shouldBeOk()

    walletMetadataDao.labelAssignments(accountId).first().shouldBeOk()
      .shouldContainExactlyInAnyOrder(
        UtxoLabelAssignment(outPoint, savings.id, isAssigned = false, updatedAt = instant(1)),
        UtxoLabelAssignment(outPoint, nonKyc.id, isAssigned = true, updatedAt = instant(0))
      )

    clock.now = instant(2)
    service.setLabels(outPoint, setOf(savings.id)).shouldBeOk()

    walletMetadataDao.labelAssignments(accountId).first().shouldBeOk()
      .shouldContainExactlyInAnyOrder(
        UtxoLabelAssignment(outPoint, savings.id, isAssigned = true, updatedAt = instant(2)),
        UtxoLabelAssignment(outPoint, nonKyc.id, isAssigned = false, updatedAt = instant(2))
      )
  }

  test("setLabels with an unknown label fails without writing anything") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    val missingId = UtxoLabelId("missing")

    service.setLabels(outPoint, setOf(savings.id, missingId))
      .shouldBeErr(UtxoMetadataServiceError.LabelNotFound(missingId))

    walletMetadataDao.labelAssignments(accountId).first().shouldBeOk().shouldBeEmpty()
  }

  test("freezes and unfreezes UTXOs") {
    service.setFrozen(setOf(outPoint, otherOutPoint), isFrozen = true).shouldBeOk()
    service.frozenOutPoints().first().shouldBeOk(setOf(outPoint, otherOutPoint))

    clock.now = instant(1)
    service.setFrozen(setOf(outPoint), isFrozen = false).shouldBeOk()
    service.frozenOutPoints().first().shouldBeOk(setOf(otherOutPoint))

    walletMetadataDao.freezeStates(accountId).first().shouldBeOk()
      .shouldContainExactlyInAnyOrder(
        UtxoFreezeState(outPoint, isFrozen = false, updatedAt = instant(1)),
        UtxoFreezeState(otherOutPoint, isFrozen = true, updatedAt = instant(0))
      )
    walletMetadataServerBackupService.requestBackupCalls.shouldBe(List(2) { accountId })
  }

  test("no-op edits do not write or request backups") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    service.setLabels(outPoint, setOf(savings.id)).shouldBeOk()
    service.setFrozen(setOf(outPoint), isFrozen = true).shouldBeOk()
    walletMetadataServerBackupService.requestBackupCalls.clear()

    clock.now = instant(1)
    service.updateLabel(savings.id, name = "Savings", inheritsToChange = true)
      .shouldBeOk(savings)
    service.setLabels(outPoint, setOf(savings.id)).shouldBeOk()
    service.setFrozen(setOf(outPoint), isFrozen = true).shouldBeOk()
    service.setFrozen(setOf(otherOutPoint), isFrozen = false).shouldBeOk()

    walletMetadataServerBackupService.requestBackupCalls.shouldBeEmpty()
    walletMetadataDao.freezeStates(accountId).first().shouldBeOk()
      .shouldBe(listOf(UtxoFreezeState(outPoint, isFrozen = true, updatedAt = instant(0))))
  }

  test("edits are stamped after the record they replace when the clock is behind") {
    clock.now = instant(10)
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    service.setLabels(outPoint, setOf(savings.id)).shouldBeOk()
    service.setFrozen(setOf(outPoint), isFrozen = true).shouldBeOk()

    clock.now = instant(5)
    val stamped = instant(10) + 1.milliseconds
    service.updateLabel(savings.id, name = "Cold storage", inheritsToChange = true)
      .shouldBeOk().updatedAt.shouldBe(stamped)
    service.setLabels(outPoint, emptySet()).shouldBeOk()
    walletMetadataDao.labelAssignments(accountId).first().shouldBeOk()
      .single().updatedAt.shouldBe(stamped)
    service.setFrozen(setOf(outPoint), isFrozen = false).shouldBeOk()
    walletMetadataDao.freezeStates(accountId).first().shouldBeOk()
      .single().updatedAt.shouldBe(stamped)
  }

  test("renames are stamped after a newer label merged in by a sync") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    val remote = savings.copy(name = "Remote", updatedAt = instant(20))
    walletMetadataDao.mergeSnapshot(
      WalletMetadataSnapshot(accountId = accountId, utxoLabels = setOf(remote))
    ).shouldBeOk()

    clock.now = instant(5)
    val renamed = service.updateLabel(savings.id, name = "Cold storage", inheritsToChange = true)
      .shouldBeOk()

    renamed.updatedAt.shouldBe(instant(20) + 1.milliseconds)
    service.labels().first().shouldBeOk(listOf(renamed))
  }

  test("edits to a label deleted by a sync fail") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    walletMetadataDao.mergeSnapshot(
      WalletMetadataSnapshot(
        accountId = accountId,
        tombstones = setOf(WalletMetadataTombstone.DeletedUtxoLabel(savings.id, instant(1)))
      )
    ).shouldBeOk()

    service.updateLabel(savings.id, name = "Cold storage", inheritsToChange = true)
      .shouldBeErr(UtxoMetadataServiceError.LabelNotFound(savings.id))
    service.setLabels(outPoint, setOf(savings.id))
      .shouldBeErr(UtxoMetadataServiceError.LabelNotFound(savings.id))
    walletMetadataDao.labelAssignments(accountId).first().shouldBeOk().shouldBeEmpty()
  }

  test("walletUtxos enriches wallet UTXOs with labels and freeze state") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    service.setLabels(outPoint, setOf(savings.id)).shouldBeOk()
    service.setFrozen(setOf(otherOutPoint), isFrozen = true).shouldBeOk()

    service.walletUtxos().test {
      awaitItem().shouldBeOk(null)

      bitcoinWalletService.spendingWallet.value = activeWallet
      awaitUntil { it.get() != null }.shouldBeOk(
        WalletUtxos(
          confirmed = listOf(
            WalletUtxo(
              utxo = confirmedUtxo,
              sourceTransaction = confirmedTransaction,
              labels = setOf(savings),
              isFrozen = false
            )
          ),
          unconfirmed = listOf(
            WalletUtxo(
              utxo = unconfirmedUtxo,
              sourceTransaction = BitcoinTransactionFake,
              labels = emptySet(),
              isFrozen = true
            )
          )
        )
      )

      service.deleteLabel(savings.id).shouldBeOk()
      awaitUntil { it.get()?.confirmed?.single()?.labels?.isEmpty() == true }
    }
  }

  test("coin control and enforcement agree on a freeze stored under an uppercase txid") {
    val upper = outPoint.copy(txid = BitcoinTransactionId(confirmedTransaction.id.uppercase()))
    walletMetadataDao.setFreezeStates(
      accountId,
      setOf(UtxoFreezeState(upper, isFrozen = true, updatedAt = instant(0)))
    ).shouldBeOk()
    bitcoinWalletService.spendingWallet.value = activeWallet

    service.frozenOutPoints().first().shouldBeOk(setOf(outPoint))
    service.walletUtxos().test {
      awaitUntil { it.get() != null }.get()?.confirmed?.single()?.isFrozen.shouldBe(true)

      clock.now = instant(1)
      service.setFrozen(setOf(outPoint), isFrozen = false).shouldBeOk()
      awaitUntil { it.get()?.confirmed?.single()?.isFrozen == false }
    }
    service.frozenOutPoints().first().shouldBeOk(emptySet())
  }

  test("walletUtxos lists a UTXO's labels in creation order") {
    val savings = service.createLabel(name = "Savings").shouldBeOk()
    clock.now = instant(1)
    val nonKyc = service.createLabel(name = "Non-KYC").shouldBeOk()
    service.setLabels(outPoint, setOf(nonKyc.id, savings.id)).shouldBeOk()
    clock.now = instant(2)
    val renamed = service.updateLabel(savings.id, name = "Cold storage", inheritsToChange = true)
      .shouldBeOk()
    bitcoinWalletService.spendingWallet.value = activeWallet

    service.walletUtxos().test {
      awaitUntil { it.get() != null }.get()
        ?.confirmed?.single()?.labels?.toList()
        .shouldBe(listOf(renamed, nonKyc))
    }
  }

  test("walletUtxos ignores a wallet that isn't the active account's") {
    otherWallet.unspentOutputsFlow.value = listOf(otherWalletUtxo)
    otherWallet.transactionsFlow.value = listOf(BitcoinTransactionFake)
    bitcoinWalletService.spendingWallet.value = otherWallet

    service.walletUtxos().test {
      awaitItem().shouldBeOk(null)

      bitcoinWalletService.spendingWallet.value = activeWallet
      awaitUntil { it.get() != null }.get()?.all?.map { it.utxo }
        .shouldBe(listOf(confirmedUtxo, unconfirmedUtxo))
    }
  }

  test("walletUtxos surfaces persistence failures") {
    databaseProvider.database().walletMetadataQueries.upsertUtxoLabel(
      accountId = accountId,
      labelId = UtxoLabelId("corrupt"),
      name = " ",
      inheritsToChange = true,
      createdAt = instant(0),
      updatedAt = instant(0)
    )
    bitcoinWalletService.spendingWallet.value = activeWallet

    service.walletUtxos().first()
      .shouldBeErrOfType<UtxoMetadataServiceError.PersistenceFailed>()
  }

  test("edits fail and reads are empty without an active account") {
    accountService.reset()

    service.createLabel(name = "Savings").shouldBeErr(UtxoMetadataServiceError.NoActiveAccount)
    service.setFrozen(setOf(outPoint), isFrozen = true)
      .shouldBeErr(UtxoMetadataServiceError.NoActiveAccount)
    service.labels().first().shouldBeOk(emptyList())
    service.frozenOutPoints().first().shouldBeOk(emptySet())
    service.walletUtxos().first().shouldBeOk(null)
  }
})

private val accountId = WalletMetadataAccountId.fromAccountId(FullAccountMock.accountId)
private val keysetId = FullAccountMock.keybox.activeSpendingKeyset.localId

private val confirmedTransaction = BitcoinTransactionReceive.copy(id = "b".repeat(64))
private val confirmedUtxo = utxo(txid = confirmedTransaction.id, vout = 0u)
private val unconfirmedUtxo = utxo(txid = BitcoinTransactionFake.id, vout = 0u)
private val otherWalletUtxo = utxo(txid = BitcoinTransactionFake.id, vout = 1u)
private val outPoint = WalletUtxoOutPoint(BitcoinTransactionId(confirmedTransaction.id), 0u)
private val otherOutPoint = WalletUtxoOutPoint(BitcoinTransactionId(BitcoinTransactionFake.id), 0u)

private fun utxo(
  txid: String,
  vout: UInt,
) = BdkUtxo(
    outPoint = BdkOutPoint(txid = txid, vout = vout),
    txOut = BdkTxOut(value = 10_000u, scriptPubkey = BdkScriptMock()),
    isSpent = false
  )

private fun instant(offset: Long) = Instant.fromEpochSeconds(1_700_000_000 + offset)
