package build.wallet.bitcoin.bdk

import build.wallet.bdk.bindings.BdkWalletFactoryMock
import build.wallet.bitcoin.BitcoinNetworkType
import build.wallet.bitcoin.descriptor.BitcoinDescriptor.Spending
import build.wallet.bitcoin.wallet.Bdk2InitialSyncCompletionDao
import build.wallet.bitcoin.wallet.Bdk2InitialSyncCompletionDaoImpl
import build.wallet.bitcoin.wallet.SpendingWalletDescriptor
import build.wallet.platform.data.FileDirectoryProvider
import build.wallet.store.KeyValueStoreFactoryFake
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import uniffi.bdk.KeychainKind

class BdkWalletProviderImplV2Tests : FunSpec({
  lateinit var provider: BdkWalletProviderImpl
  lateinit var directory: File
  lateinit var initialSyncCompletionDao: Bdk2InitialSyncCompletionDao

  // A new provider has empty caches, like a fresh app launch, but shares the databases on disk.
  fun newProvider() =
    BdkWalletProviderImpl(
      bdkWalletFactory = BdkWalletFactoryMock(),
      bdkDatabaseConfigProvider = BdkDatabaseConfigProviderMock(),
      fileDirectoryProvider = object : FileDirectoryProvider {
        override fun appDir(): String = directory.absolutePath
      },
      bdk2InitialSyncCompletionDao = initialSyncCompletionDao
    )

  fun databaseFile(identifier: String) = File(directory, "databases/$identifier-bdk.db")

  beforeTest {
    directory = Files.createTempDirectory("test-bdk2").toFile()
    initialSyncCompletionDao = Bdk2InitialSyncCompletionDaoImpl(KeyValueStoreFactoryFake())
    provider = newProvider()
  }

  afterTest {
    directory.deleteRecursively()
  }

  test("getPersister caches instances per identifier") {
    val persister1 = provider.getPersister("test-wallet")
    val persister2 = provider.getPersister("test-wallet")

    persister1.shouldBeSameInstanceAs(persister2)
  }

  test("getBdkWalletV2 caches wallet instances per identifier") {
    val descriptor =
      SpendingWalletDescriptor(
        identifier = "test-wallet",
        networkType = BitcoinNetworkType.BITCOIN,
        receivingDescriptor = Spending(EXTERNAL_DESCRIPTOR),
        changeDescriptor = Spending(INTERNAL_DESCRIPTOR)
      )

    val wallet1 = provider.getBdkWalletV2(descriptor).shouldBeOk()
    val wallet2 = provider.getBdkWalletV2(descriptor).shouldBeOk()

    wallet1.shouldBeSameInstanceAs(wallet2)
  }

  test("getBdkWalletV2 returns an error when the database can't be opened") {
    // A file where the databases directory should be, so the database can't be created.
    File(directory, "databases").writeText("")
    val descriptor =
      SpendingWalletDescriptor(
        identifier = "unopenable-wallet",
        networkType = BitcoinNetworkType.BITCOIN,
        receivingDescriptor = Spending(EXTERNAL_DESCRIPTOR),
        changeDescriptor = Spending(INTERNAL_DESCRIPTOR)
      )

    provider.getBdkWalletV2(descriptor).shouldBeErrOfType<Throwable>()
  }

  test("getBdkWalletV2 returns an error for an invalid descriptor") {
    val descriptor =
      SpendingWalletDescriptor(
        identifier = "invalid-descriptor-wallet",
        networkType = BitcoinNetworkType.BITCOIN,
        receivingDescriptor = Spending("not a descriptor"),
        changeDescriptor = Spending(INTERNAL_DESCRIPTOR)
      )

    provider.getBdkWalletV2(descriptor).shouldBeErrOfType<Throwable>()
  }

  test("getBdkWalletV2 creates a wallet on an empty database and keeps the sync marker") {
    val descriptor = descriptor("empty-database-wallet")
    // Opening the persister creates the file, so the database exists but holds no wallet.
    provider.getPersister(descriptor.identifier)
    databaseFile(descriptor.identifier).exists().shouldBe(true)
    initialSyncCompletionDao.markComplete(descriptor.identifier).shouldBeOk()

    provider.getBdkWalletV2(descriptor).shouldBeOk()

    initialSyncCompletionDao.isComplete(descriptor.identifier).shouldBeOk().shouldBe(true)
  }

  test("getBdkWalletV2 resets a database whose descriptors don't match, keeping legacy tables") {
    val descriptor = descriptor("mismatched-wallet")
    val original = provider.getBdkWalletV2(descriptor).shouldBeOk()
    val originalAddress = original.revealNextAddress(KeychainKind.EXTERNAL).address.toString()
    original.persist(provider.getPersister(descriptor.identifier))
    initialSyncCompletionDao.markComplete(descriptor.identifier).shouldBeOk()
    addLegacyDerivationIndex(databaseFile(descriptor.identifier))

    // Same identifier, different descriptors: the stored changeset can't load for them.
    val swapped =
      descriptor.copy(
        receivingDescriptor = Spending(INTERNAL_DESCRIPTOR),
        changeDescriptor = Spending(EXTERNAL_DESCRIPTOR)
      )
    val recreated = newProvider().getBdkWalletV2(swapped).shouldBeOk()

    recreated.revealNextAddress(KeychainKind.EXTERNAL).address.toString()
      .shouldNotBe(originalAddress)
    initialSyncCompletionDao.isComplete(descriptor.identifier).shouldBeOk().shouldBe(false)
    legacyDerivationIndex(databaseFile(descriptor.identifier)).shouldBe(50)
    // The reset database loads again on the next launch, with the new descriptors.
    newProvider().getBdkWalletV2(swapped).shouldBeOk()
  }

  test("getBdkWalletV2 resets a database whose BDK2 tables are broken, keeping legacy tables") {
    val descriptor = descriptor("broken-schema-wallet")
    val original = provider.getBdkWalletV2(descriptor).shouldBeOk()
    original.revealNextAddress(KeychainKind.EXTERNAL)
    original.persist(provider.getPersister(descriptor.identifier)).shouldBe(true)
    initialSyncCompletionDao.markComplete(descriptor.identifier).shouldBeOk()
    val databaseFile = databaseFile(descriptor.identifier)
    addLegacyDerivationIndex(databaseFile)
    // The schema bookkeeping still claims the table exists, so BDK2 reads it and fails.
    executeSql(databaseFile, "DROP TABLE bdk_wallet")

    val reset = newProvider().getBdkWalletV2(descriptor).shouldBeOk()

    reset.derivationIndex(KeychainKind.EXTERNAL).shouldBe(null)
    initialSyncCompletionDao.isComplete(descriptor.identifier).shouldBeOk().shouldBe(false)
    legacyDerivationIndex(databaseFile).shouldBe(50)
    newProvider().getBdkWalletV2(descriptor).shouldBeOk()
  }

  test("getBdkWalletV2 deletes a file sqlite can't read and removes its side files") {
    val descriptor = descriptor("corrupt-wallet")
    File(directory, "databases").mkdirs()
    databaseFile(descriptor.identifier).writeText("this is not a sqlite database")
    val walFile = File(directory, "databases/${descriptor.identifier}-bdk.db-wal")
    walFile.writeText("stale wal")
    initialSyncCompletionDao.markComplete(descriptor.identifier).shouldBeOk()

    val wallet = provider.getBdkWalletV2(descriptor).shouldBeOk()

    walFile.exists().shouldBe(false)
    initialSyncCompletionDao.isComplete(descriptor.identifier).shouldBeOk().shouldBe(false)
    // The recreated database is the one the provider now hands out and persists into.
    wallet.revealNextAddress(KeychainKind.EXTERNAL)
    wallet.persist(provider.getPersister(descriptor.identifier)).shouldBe(true)
    newProvider().getBdkWalletV2(descriptor).shouldBeOk()
      .derivationIndex(KeychainKind.EXTERNAL).shouldBe(0u)
  }

  test("getBdkWalletV2 returns the load error and keeps a database that may load later") {
    val descriptor = descriptor("readonly-wallet")
    File(directory, "databases").mkdirs()
    // An empty read-only file: sqlite opens it, but can't write BDK2's tables into it. That is
    // an environment problem, not a broken database, so nothing may be deleted.
    val databaseFile = databaseFile(descriptor.identifier)
    databaseFile.writeText("")
    databaseFile.setWritable(false).shouldBe(true)
    initialSyncCompletionDao.markComplete(descriptor.identifier).shouldBeOk()

    provider.getBdkWalletV2(descriptor).shouldBeErrOfType<Bdk2WalletLoadException>()
      .message.shouldContain("readonly")

    databaseFile.exists().shouldBe(true)
    initialSyncCompletionDao.isComplete(descriptor.identifier).shouldBeOk().shouldBe(true)
  }

  test("getBdkWalletV2 keeps an unusable database when the sync marker can't be cleared") {
    val descriptor = descriptor("marker-failure-wallet")
    File(directory, "databases").mkdirs()
    val databaseFile = databaseFile(descriptor.identifier)
    databaseFile.writeText("this is not a sqlite database")
    initialSyncCompletionDao.markComplete(descriptor.identifier).shouldBeOk()
    val failingDao = FailingInvalidateDao(initialSyncCompletionDao)
    initialSyncCompletionDao = failingDao
    provider = newProvider()

    // The sanitized load error comes back, without the create error or the marker error.
    failingDao.failInvalidate = true
    provider.getBdkWalletV2(descriptor).shouldBeErrOfType<Bdk2WalletLoadException>()
      .message.shouldContain("not a database")
    databaseFile.readText().shouldBe("this is not a sqlite database")
    failingDao.isComplete(descriptor.identifier).shouldBeOk().shouldBe(true)

    // The next attempt retries the whole recovery.
    failingDao.failInvalidate = false
    provider.getBdkWalletV2(descriptor).shouldBeOk()
    databaseFile.readText().shouldNotBe("this is not a sqlite database")
    failingDao.isComplete(descriptor.identifier).shouldBeOk().shouldBe(false)
  }

  test("concurrent callers share one persister") {
    val persisters = concurrently { provider.getPersister("concurrent-persister") }
    persisters.forEach { it.shouldBeSameInstanceAs(persisters.first()) }
  }

  test("concurrent callers share one wallet") {
    val descriptor = SpendingWalletDescriptor(
      identifier = "concurrent-wallet",
      networkType = BitcoinNetworkType.BITCOIN,
      receivingDescriptor = Spending(EXTERNAL_DESCRIPTOR),
      changeDescriptor = Spending(INTERNAL_DESCRIPTOR)
    )
    val wallets = concurrently { provider.getBdkWalletV2(descriptor).shouldBeOk() }
    wallets.forEach { it.shouldBeSameInstanceAs(wallets.first()) }
    val address = wallets.first().revealNextAddress(KeychainKind.EXTERNAL)
    wallets.forEach { it.derivationIndex(KeychainKind.EXTERNAL).shouldBe(address.index) }
  }
})

/** Runs [sql] on the database through JDBC, as another process with its own connection would. */
private fun executeSql(databaseFile: File, sql: String) {
  DriverManager.getConnection("jdbc:sqlite:${databaseFile.absolutePath}").use { connection ->
    connection.createStatement().use { it.executeUpdate(sql) }
  }
}

/** Adds the table legacy BDK keeps its issued address indices in, with index 50 handed out. */
private fun addLegacyDerivationIndex(databaseFile: File) {
  executeSql(
    databaseFile,
    "CREATE TABLE last_derivation_indices (keychain TEXT PRIMARY KEY, value INTEGER)"
  )
  executeSql(databaseFile, "INSERT INTO last_derivation_indices VALUES ('External', 50)")
}

private fun legacyDerivationIndex(databaseFile: File): Int? =
  DriverManager.getConnection("jdbc:sqlite:${databaseFile.absolutePath}").use { connection ->
    connection.createStatement().use { statement ->
      statement.executeQuery("SELECT value FROM last_derivation_indices WHERE keychain = 'External'")
        .use { rows -> if (rows.next()) rows.getInt(1) else null }
    }
  }

private fun descriptor(identifier: String) =
  SpendingWalletDescriptor(
    identifier = identifier,
    networkType = BitcoinNetworkType.BITCOIN,
    receivingDescriptor = Spending(EXTERNAL_DESCRIPTOR),
    changeDescriptor = Spending(INTERNAL_DESCRIPTOR)
  )

private class FailingInvalidateDao(
  private val delegate: Bdk2InitialSyncCompletionDao,
) : Bdk2InitialSyncCompletionDao by delegate {
  var failInvalidate = false

  override suspend fun invalidate(walletIdentifier: String): Result<Unit, Throwable> =
    if (failInvalidate) {
      Err(IllegalStateException("store unavailable"))
    } else {
      delegate.invalidate(walletIdentifier)
    }
}

private suspend fun <T> concurrently(block: suspend () -> T): List<T> = coroutineScope {
  val ready = Channel<Unit>(8)
  val start = CompletableDeferred<Unit>()
  val callers = List(8) {
    async(Dispatchers.IO) {
      ready.send(Unit)
      start.await()
      block()
    }
  }
  repeat(callers.size) { ready.receive() }
  start.complete(Unit)
  callers.awaitAll()
}

private const val EXTERNAL_DESCRIPTOR =
  "wsh(sortedmulti(2,[a0a76f7a/84'/0'/0']xpub6CeEJqRzUbpUHsEkbz65NLzHYzrT5TpngE2pmuikVFJgSwU7hjEVpjeroQkdbGKLksMDnXPRxvif9jM2jBGxBXKdZYXNBLwG23tEqkAneEn/0/*,[18240e16/84'/0'/0']xpub6CF6yNxSPoNFJESR4xoxzTGKF6GZad5zdB14waPanqnkFWsNAuYNzq2y7nZk5TGiPcGjY8P3ZwrdixbsSp9uVMZ4QtRkMdUNHUsabMnPbKD/0/*,[afc9474a/84'/0'/0']xpub6CHktMjw1eKdvXgiYdzHVr58KfKnoZpZHqDmTD8MMPJA5vom1sd1TdrNnNESvrxXgZDUMeyBjg2wQYnmMXB767nwh5Z8eNDeFmdPrDdmKaq/0/*))"

private const val INTERNAL_DESCRIPTOR =
  "wsh(sortedmulti(2,[a0a76f7a/84'/0'/0']xpub6CeEJqRzUbpUHsEkbz65NLzHYzrT5TpngE2pmuikVFJgSwU7hjEVpjeroQkdbGKLksMDnXPRxvif9jM2jBGxBXKdZYXNBLwG23tEqkAneEn/1/*,[18240e16/84'/0'/0']xpub6CF6yNxSPoNFJESR4xoxzTGKF6GZad5zdB14waPanqnkFWsNAuYNzq2y7nZk5TGiPcGjY8P3ZwrdixbsSp9uVMZ4QtRkMdUNHUsabMnPbKD/1/*,[afc9474a/84'/0'/0']xpub6CHktMjw1eKdvXgiYdzHVr58KfKnoZpZHqDmTD8MMPJA5vom1sd1TdrNnNESvrxXgZDUMeyBjg2wQYnmMXB767nwh5Z8eNDeFmdPrDdmKaq/1/*))"
