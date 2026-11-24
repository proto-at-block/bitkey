@file:OptIn(ExperimentalCoroutinesApi::class)

package build.wallet.bitcoin.metadata

import bitkey.recovery.WalletMetadataServerBackupService
import build.wallet.account.AccountService
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.transactions.BitcoinTransaction
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.bitcoin.utxo.walletUtxosOf
import build.wallet.bitkey.account.Account
import build.wallet.bitkey.account.FullAccount
import build.wallet.db.DbError
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logFailure
import build.wallet.platform.random.UuidGenerator
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.binding
import com.github.michaelbull.result.coroutines.CoroutineBindingScope
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.datetime.Clock

@BitkeyInject(AppScope::class)
class UtxoMetadataServiceImpl(
  private val accountService: AccountService,
  private val bitcoinWalletService: BitcoinWalletService,
  private val walletMetadataDao: WalletMetadataDao,
  private val walletMetadataServerBackupService: WalletMetadataServerBackupService,
  private val uuidGenerator: UuidGenerator,
  private val clock: Clock,
) : UtxoMetadataService {
  override fun labels(): Flow<Result<List<UtxoLabel>, UtxoMetadataServiceError>> =
    accountService.activeAccount()
      .flatMapLatest { account ->
        when (account) {
          null -> flowOf(Ok(emptyList()))
          else ->
            walletMetadataDao
              .utxoLabels(WalletMetadataAccountId.fromAccountId(account.accountId))
              .map { result ->
                result.map { it.sortedWith(UtxoLabel.creationOrder) }.mapPersistenceError()
              }
        }
      }

  override suspend fun createLabel(
    name: String,
    inheritsToChange: Boolean,
  ): Result<UtxoLabel, UtxoMetadataServiceError> =
    editMetadata { accountId ->
      val normalizedName = UtxoLabel.normalizeName(name).bind()
      val now = clock.now()
      val label = UtxoLabel(
        id = UtxoLabelId(uuidGenerator.random()),
        name = normalizedName,
        inheritsToChange = inheritsToChange,
        createdAt = now,
        updatedAt = now
      )
      val result = walletMetadataDao.createUtxoLabel(accountId, label).mapPersistenceError().bind()
      when (result) {
        is CreateUtxoLabelResult.NameTaken ->
          Err(UtxoMetadataServiceError.DuplicateLabelName(result.existingLabelId)).bind()
        CreateUtxoLabelResult.Created -> requestBackup(accountId)
      }
      label
    }

  override suspend fun updateLabel(
    labelId: UtxoLabelId,
    name: String,
    inheritsToChange: Boolean,
  ): Result<UtxoLabel, UtxoMetadataServiceError> =
    editMetadata { accountId ->
      val normalizedName = UtxoLabel.normalizeName(name).bind()
      val result = walletMetadataDao
        .updateUtxoLabel(accountId, labelId, normalizedName, inheritsToChange, now = clock.now())
        .mapPersistenceError()
        .bind()
      when (result) {
        UpdateUtxoLabelResult.LabelNotFound ->
          Err(UtxoMetadataServiceError.LabelNotFound(labelId)).bind()
        is UpdateUtxoLabelResult.NameTaken ->
          Err(UtxoMetadataServiceError.DuplicateLabelName(result.existingLabelId)).bind()
        is UpdateUtxoLabelResult.Applied -> {
          if (result.changed) requestBackup(accountId)
          result.label
        }
      }
    }

  override suspend fun deleteLabel(labelId: UtxoLabelId): Result<Unit, UtxoMetadataServiceError> =
    editMetadata { accountId ->
      walletMetadataDao.utxoLabel(accountId, labelId).mapPersistenceError().bind()
        ?: return@editMetadata
      walletMetadataDao
        .deleteUtxoLabel(accountId = accountId, labelId = labelId, deletedAt = clock.now())
        .mapPersistenceError()
        .bind()
      requestBackup(accountId)
    }

  override suspend fun setLabels(
    outPoint: WalletUtxoOutPoint,
    labelIds: Set<UtxoLabelId>,
  ): Result<Unit, UtxoMetadataServiceError> =
    editMetadata { accountId ->
      val result = walletMetadataDao
        .setUtxoLabels(accountId, outPoint, labelIds, now = clock.now())
        .mapPersistenceError()
        .bind()
      when (result) {
        is SetUtxoLabelsResult.LabelNotFound ->
          Err(UtxoMetadataServiceError.LabelNotFound(result.labelId)).bind()
        is SetUtxoLabelsResult.Applied -> if (result.changed) requestBackup(accountId)
      }
    }

  override suspend fun setFrozen(
    outPoints: Set<WalletUtxoOutPoint>,
    isFrozen: Boolean,
  ): Result<Unit, UtxoMetadataServiceError> =
    editMetadata { accountId ->
      val changed = walletMetadataDao
        .setUtxosFrozen(accountId, outPoints, isFrozen, now = clock.now())
        .mapPersistenceError()
        .bind()
      if (changed) requestBackup(accountId)
    }

  override fun walletUtxos(): Flow<Result<WalletUtxos?, UtxoMetadataServiceError>> =
    accountService.activeAccount()
      .flatMapLatest { account ->
        when (account) {
          null -> flowOf(Ok(null))
          else -> {
            val accountId = WalletMetadataAccountId.fromAccountId(account.accountId)
            combine(
              walletOutputs(account),
              walletMetadataDao.utxoLabels(accountId),
              walletMetadataDao.labelAssignments(accountId),
              walletMetadataDao.freezeStates(accountId)
            ) { outputs, labelsResult, labelAssignmentsResult, freezeStatesResult ->
              binding {
                val labels = labelsResult.bind()
                val labelAssignments = labelAssignmentsResult.bind()
                val freezeStates = freezeStatesResult.bind()
                outputs?.let {
                  walletUtxosOf(it.utxos, it.transactions, labels, labelAssignments, freezeStates)
                }
              }.mapPersistenceError()
            }.distinctUntilChanged()
          }
        }
      }

  override fun frozenOutPoints(): Flow<Result<Set<WalletUtxoOutPoint>, UtxoMetadataServiceError>> =
    accountService.activeAccount()
      .flatMapLatest { account ->
        when (account) {
          null -> flowOf(Ok(emptySet()))
          else ->
            walletMetadataDao
              .freezeStates(WalletMetadataAccountId.fromAccountId(account.accountId))
              .map { result ->
                result
                  .map { states -> states.frozenOutPoints() }
                  .mapPersistenceError()
              }
        }
      }

  /**
   * Emits the outputs of [account]'s active spending wallet, or `null` until it has loaded. Reads
   * the wallet directly rather than [BitcoinWalletService.transactionsData], which can briefly
   * hold the previous wallet's data after a switch and re-emits on every fiat price update.
   */
  private fun walletOutputs(account: Account): Flow<WalletOutputs?> {
    val keysetId = (account as? FullAccount)?.keybox?.activeSpendingKeyset?.localId
    return bitcoinWalletService.spendingWallet()
      .flatMapLatest { wallet ->
        when {
          wallet == null || wallet.identifier != keysetId -> flowOf(null)
          else ->
            combine(wallet.unspentOutputs(), wallet.transactions()) { utxos, transactions ->
              WalletOutputs(utxos, transactions)
            }.onStart<WalletOutputs?> { emit(null) }
        }
      }
  }

  private suspend fun <T> editMetadata(
    block: suspend CoroutineBindingScope<UtxoMetadataServiceError>.(WalletMetadataAccountId) -> T,
  ): Result<T, UtxoMetadataServiceError> =
    coroutineBinding {
      val accountId = activeMetadataAccountId().bind()
      block(accountId)
    }

  /** Best-effort: a local edit should never fail because backup scheduling failed. */
  private suspend fun requestBackup(accountId: WalletMetadataAccountId) {
    walletMetadataServerBackupService.requestBackup(accountId)
      .logFailure { "Failed to request wallet metadata backup after UTXO metadata edit" }
  }

  private suspend fun activeMetadataAccountId(): Result<WalletMetadataAccountId, UtxoMetadataServiceError> =
    when (val account = accountService.activeAccount().first()) {
      null -> Err(UtxoMetadataServiceError.NoActiveAccount)
      else -> Ok(WalletMetadataAccountId.fromAccountId(account.accountId))
    }

  private fun <T> Result<T, DbError>.mapPersistenceError(): Result<T, UtxoMetadataServiceError> =
    mapError { UtxoMetadataServiceError.PersistenceFailed(it) }

  private data class WalletOutputs(
    val utxos: List<BdkUtxo>,
    val transactions: List<BitcoinTransaction>,
  )
}
