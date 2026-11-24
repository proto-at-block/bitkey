package build.wallet.recovery.sweep.history

import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.database.BitkeyDatabaseProviderImpl
import build.wallet.sqldelight.inMemorySqlDriver
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import kotlinx.coroutines.flow.first
import kotlinx.datetime.Instant

class RecoveryTransactionDaoImplTests : FunSpec({
  val sqlDriver = inMemorySqlDriver()
  lateinit var dao: RecoveryTransactionDao

  fun recoveryTransaction(
    txid: String,
    broadcastAt: Instant,
    reason: RecoveryTransactionReason? = RecoveryTransactionReason.RECOVERY,
  ) = RecoveryTransaction(
    txid = BitcoinTransactionId(txid),
    sourceKeysetId = "source-keyset-id",
    destinationKeysetId = "destination-keyset-id",
    amountSats = 10_000UL,
    feeSats = 200UL,
    broadcastAt = broadcastAt,
    reason = reason
  )

  val first = recoveryTransaction("a".repeat(64), Instant.fromEpochSeconds(1_700_000_000))
  val second = recoveryTransaction("b".repeat(64), Instant.fromEpochSeconds(1_700_000_100))

  beforeTest {
    dao = RecoveryTransactionDaoImpl(BitkeyDatabaseProviderImpl(sqlDriver.factory))
  }

  test("nothing saved reads back empty") {
    dao.transactions().first().value.shouldBeEmpty()
  }

  test("saved transactions read back whole, oldest first") {
    dao.save(listOf(second, first)).value

    dao.transactions().first().value.shouldContainExactly(first, second)
  }

  test("each reason reads back, and so does a row without one") {
    val rows = (RecoveryTransactionReason.entries + null).mapIndexed { index, reason ->
      recoveryTransaction("$index".repeat(64), Instant.fromEpochSeconds(1_700_000_000L + index), reason)
    }
    dao.save(rows).value

    dao.transactions().first().value.shouldContainExactly(rows)
  }

  test("a transaction saved again keeps its first row") {
    dao.save(listOf(first)).value
    dao.save(listOf(first.copy(broadcastAt = Instant.fromEpochSeconds(1_800_000_000), amountSats = 1UL))).value

    dao.transactions().first().value.shouldContainExactly(first)
  }
})
