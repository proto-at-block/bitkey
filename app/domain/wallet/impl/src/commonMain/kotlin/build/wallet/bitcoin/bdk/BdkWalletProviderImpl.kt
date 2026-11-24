package build.wallet.bitcoin.bdk

import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkWallet
import build.wallet.bdk.bindings.BdkWalletFactory
import build.wallet.bdk.bindings.wallet
import build.wallet.bitcoin.descriptor.BitcoinDescriptor
import build.wallet.bitcoin.wallet.Bdk2InitialSyncCompletionDao
import build.wallet.bitcoin.wallet.WalletDescriptor
import build.wallet.catchingResult
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logError
import build.wallet.logging.logFailure
import build.wallet.platform.data.File.join
import build.wallet.platform.data.FileDirectoryProvider
import build.wallet.platform.data.databasesDir
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.flatMap
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.onFailure
import com.github.michaelbull.result.onSuccess
import com.github.michaelbull.result.orElse
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import uniffi.bdk.Descriptor
import uniffi.bdk.LoadWithPersistException
import uniffi.bdk.Network
import uniffi.bdk.Persister
import uniffi.bdk.Wallet as BdkV2Wallet

/**
 * Creates and caches [BdkWallet] instances. This class should be initialized
 * as a singleton in the DI graph.
 */

@BitkeyInject(AppScope::class)
class BdkWalletProviderImpl(
  private val bdkWalletFactory: BdkWalletFactory,
  private val bdkDatabaseConfigProvider: BdkDatabaseConfigProvider,
  private val fileDirectoryProvider: FileDirectoryProvider,
  private val bdk2InitialSyncCompletionDao: Bdk2InitialSyncCompletionDao,
) : BdkWalletProvider {
  /**
   * Using suspending lock to ensure that we maintain a single [BdkWallet] instance
   * per descriptor set. This is to avoid BDK race conditions: https://github.com/bitcoindevkit/bdk/issues/915.
   */
  private val bdkLock = Mutex(locked = false)
  private val wallets = mutableMapOf<String, BdkWallet>()

  /**
   * Serializes BDK2 wallet loads, including the database recovery in [recreateDatabase], so one
   * identifier never has two wallets open on the same database.
   */
  private val bdkV2Lock = Mutex(locked = false)
  private val walletsV2 = mutableMapOf<String, BdkV2Wallet>()
  private val persistersLock = SynchronizedObject()
  private val persisters = mutableMapOf<String, Persister>()

  override suspend fun getBdkWallet(
    walletDescriptor: WalletDescriptor,
  ): Result<BdkWallet, BdkError> =
    coroutineBinding {
      bdkLock.withLock {
        val key = hashKeyForWallet(walletDescriptor)
        wallets.getOrPut(key) {
          createBdkWallet(walletDescriptor).bind()
        }
      }
    }

  override suspend fun getBdkWalletV2(
    walletDescriptor: WalletDescriptor,
  ): Result<BdkV2Wallet, Throwable> =
    bdkV2Lock.withLock {
      val key = walletDescriptor.identifier
      walletsV2[key]?.let { return@withLock Ok(it) }

      // Opening the database and parsing the descriptors can throw too, for example when storage
      // is full, so they run inside catchingResult and fail as an Err like the rest.
      catchingResult {
        val network = walletDescriptor.networkType.bdkNetworkV2
        Descriptors(
          external = Descriptor(walletDescriptor.receivingDescriptor.raw, network),
          internal = Descriptor(walletDescriptor.changeDescriptor.raw, network),
          network = network
        )
      }
        .flatMap { descriptors -> loadOrCreateWallet(key, descriptors) }
        .onSuccess { wallet -> walletsV2[key] = wallet }
        .onFailure { error ->
          logError { "BDK2 wallet open failed (error=${error.name})" }
        }
    }

  /**
   * Loads the wallet from its database, creating it when the database is empty.
   *
   * A database that fails to load for a lasting reason is rebuilt by [recreateDatabase]: BDK2
   * state is fully recoverable from the chain, so a fresh database plus a full scan beats a wallet
   * that fails on every launch. Creating on a database that already holds a wallet always fails
   * with `DataAlreadyExists`, so this never creates over a non-empty database.
   */
  private suspend fun loadOrCreateWallet(
    identifier: String,
    descriptors: Descriptors,
  ): Result<BdkV2Wallet, Throwable> {
    val persister = catchingResult { getPersister(identifier) }.getOrElse { return Err(it) }
    return catchingResult {
      BdkV2Wallet.load(
        descriptor = descriptors.external,
        changeDescriptor = descriptors.internal,
        persister = persister,
        lookahead = BdkWalletSyncerV2.WIDE_SYNC_LOOKAHEAD
      )
    }.orElse { loadError ->
      when (val failure = classifyLoadError(loadError)) {
        LoadFailure.EmptyDatabase -> createWallet(descriptors, persister)
        is LoadFailure.Unusable -> recreateDatabase(identifier, descriptors, loadError, failure)
        // Not the create error: the load error is the real cause and belongs in the log.
        LoadFailure.Transient -> Err(loadError.sanitized())
      }
    }
  }

  /**
   * Empties the wallet's BDK2 storage and creates a fresh wallet on it.
   *
   * Legacy BDK keeps its own tables in the same file, among them the derivation indices of
   * addresses it handed out, which no chain scan can rebuild. So a readable database keeps every
   * non-BDK2 table and only has BDK2's `bdk_` tables dropped. The whole file goes only when sqlite
   * can't read it at all.
   *
   * The initial sync marker is cleared first, so the fresh wallet full scans before its data is
   * trusted. If clearing fails nothing is touched and the load error is returned, so the next
   * attempt retries the whole recovery. The cached [Persister] is closed and reopened either way,
   * so no connection carries the old schema into the new wallet.
   */
  private suspend fun recreateDatabase(
    identifier: String,
    descriptors: Descriptors,
    loadError: Throwable,
    failure: LoadFailure.Unusable,
  ): Result<BdkV2Wallet, Throwable> {
    // Error names only: BDK's load and create errors can quote descriptors in their messages.
    logError {
      "BDK2 wallet database unusable, resetting it (error=${loadError.name}, deleteFile=${failure.deleteFile})"
    }
    bdk2InitialSyncCompletionDao.invalidate(identifier)
      .onFailure { error ->
        logError {
          "BDK2 initial sync marker clear failed, keeping the unusable database (error=${error.name})"
        }
        return Err(loadError.sanitized())
      }

    return catchingResult {
      synchronized(persistersLock) {
        val persister = persisters.remove(identifier)
        if (failure.deleteFile) {
          persister?.destroy()
          databaseFiles(identifier).forEach { FileSystem.SYSTEM.delete(it, mustExist = false) }
        } else {
          try {
            (persister ?: Persister.newSqlite(databasePath(identifier))).resetBdkTables()
          } finally {
            persister?.destroy()
          }
        }
      }
    }
      .flatMap { catchingResult { getPersister(identifier) } }
      .flatMap { persister -> createWallet(descriptors, persister) }
      .onFailure { error ->
        logError { "BDK2 wallet database reset failed (error=${error.name})" }
      }
  }

  private fun createWallet(
    descriptors: Descriptors,
    persister: Persister,
  ): Result<BdkV2Wallet, Throwable> =
    catchingResult {
      BdkV2Wallet(
        descriptor = descriptors.external,
        changeDescriptor = descriptors.internal,
        network = descriptors.network,
        persister = persister,
        lookahead = BdkWalletSyncerV2.WIDE_SYNC_LOOKAHEAD
      )
    }

  private fun classifyLoadError(error: Throwable): LoadFailure =
    when (error) {
      // The database holds no wallet, the normal first open.
      is LoadWithPersistException.CouldNotLoad -> LoadFailure.EmptyDatabase
      // The stored changeset doesn't match these descriptors, or can't build a wallet. It never
      // will on a later launch either, but the file itself is fine.
      is LoadWithPersistException.InvalidChangeSet -> LoadFailure.Unusable(deleteFile = false)
      // A sqlite error. Only messages that say the file is broken, or that BDK2's tables don't
      // have the shape it expects, justify touching it. Anything else, known or not, may be
      // about the environment and is left for a later attempt.
      is LoadWithPersistException.Persist ->
        when {
          error.messageMatches(UNREADABLE_FILE_ERRORS) -> LoadFailure.Unusable(deleteFile = true)
          error.messageMatches(BROKEN_SCHEMA_ERRORS) -> LoadFailure.Unusable(deleteFile = false)
          else -> LoadFailure.Transient
        }
      // Not a load error from BDK2 at all, so nothing is known about the database.
      else -> LoadFailure.Transient
    }

  private fun LoadWithPersistException.Persist.messageMatches(fragments: List<String>) =
    fragments.any { errorMessage.contains(it, ignoreCase = true) }

  override fun getPersister(identifier: String): Persister = synchronized(persistersLock) {
    persisters.getOrPut(identifier) {
      val databaseDir = fileDirectoryProvider.databasesDir()
      FileSystem.SYSTEM.createDirectories(databaseDir.toPath())
      Persister.newSqlite(databasePath(identifier))
    }
  }

  private fun databasePath(identifier: String): String =
    fileDirectoryProvider.databasesDir().join("$identifier-bdk.db")

  /**
   * The wallet's sqlite file and the side files sqlite keeps next to it. Legacy BDK stores its own
   * tables in the same file, so deleting these also discards that identifier's legacy BDK state.
   */
  private fun databaseFiles(identifier: String): List<Path> {
    val databasePath = databasePath(identifier)
    return listOf("", "-wal", "-shm", "-journal").map { suffix -> "$databasePath$suffix".toPath() }
  }

  /**
   * Creates a new instance of [BdkWallet] for given descriptors.
   */
  private suspend fun createBdkWallet(
    walletDescriptor: WalletDescriptor,
  ): Result<BdkWallet, BdkError> {
    val sqliteConfig = bdkDatabaseConfigProvider.sqliteConfig(walletDescriptor.identifier)
    return bdkWalletFactory
      .wallet(
        descriptor = walletDescriptor.receivingDescriptor.raw,
        changeDescriptor = walletDescriptor.changeDescriptor.raw,
        network = walletDescriptor.networkType.bdkNetwork,
        databaseConfig = sqliteConfig
      )
      .result
      .logFailure { "Error creating BDK wallet" }
  }

  /**
   * Creates unique key for identifying unique [BdkWallet] instances in the memory cache.
   */
  private fun hashKeyForWallet(walletDescriptor: WalletDescriptor): String {
    return buildString {
      append(walletDescriptor.changeDescriptor)
      append("-")
      append(walletDescriptor.receivingDescriptor.digest())
      append("-")
      append(walletDescriptor.changeDescriptor.digest())
    }
  }

  /**
   * Digests the [BitcoinDescriptor] to create a unique key for identifying
   */
  private fun BitcoinDescriptor.digest(): String = raw.encodeUtf8().sha256().sha256().utf8()

  private class Descriptors(
    val external: Descriptor,
    val internal: Descriptor,
    val network: Network,
  )

  private sealed interface LoadFailure {
    /** No wallet stored yet; create one on this database. */
    data object EmptyDatabase : LoadFailure

    /**
     * The database can't be loaded now and won't be later; rebuild BDK2's state. With
     * [deleteFile] the whole file goes, otherwise only BDK2's tables are dropped.
     */
    data class Unusable(val deleteFile: Boolean) : LoadFailure

    /** The database may load fine on a later attempt; leave it alone. */
    data object Transient : LoadFailure
  }

  private companion object {
    /**
     * Fragments of sqlite error messages that mean sqlite can't read the file at all, so nothing
     * in it, legacy tables included, can be kept.
     */
    val UNREADABLE_FILE_ERRORS = listOf(
      "file is not a database",
      "malformed",
      "file is encrypted"
    )

    /**
     * Fragments of sqlite error messages that mean BDK2's own tables don't have the shape it
     * expects, while the file is readable. Locked, busy, I/O, permission and similar errors are
     * deliberately absent from both lists.
     */
    val BROKEN_SCHEMA_ERRORS = listOf(
      "no such table",
      "no such column",
      "has no column",
      "datatype mismatch",
      "database schema"
    )
  }
}

private val Throwable.name: String
  get() = this::class.simpleName ?: "UnknownError"

/**
 * The returned load error without BDK's message. An `InvalidChangeSet` message quotes the stored
 * and expected descriptors, and callers log the errors they get back, so only the variant name
 * and, for sqlite errors, sqlite's own message survive.
 */
private fun Throwable.sanitized(): Throwable =
  when (this) {
    is LoadWithPersistException.Persist -> Bdk2WalletLoadException("Persist: $errorMessage")
    is LoadWithPersistException -> Bdk2WalletLoadException(name)
    else -> this
  }

/** A BDK2 wallet failed to load from its database and the database was left as it was. */
class Bdk2WalletLoadException(message: String) : Exception(message)
