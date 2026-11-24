package build.wallet.bitcoin.metadata

import build.wallet.bitcoin.utxo.WalletUtxos
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow

/**
 * Domain service for coin control metadata on the active account: UTXO labels, which UTXOs they
 * are applied to, and which UTXOs are frozen.
 */
interface UtxoMetadataService {
  /**
   * Emits labels for the active account in creation order, or an empty list when there is no
   * active account.
   */
  fun labels(): Flow<Result<List<UtxoLabel>, UtxoMetadataServiceError>>

  /**
   * Creates a label named [name] after [UtxoLabel.normalizeName]. Fails with
   * [UtxoMetadataServiceError.DuplicateLabelName] if another label already has that name, ignoring
   * case.
   */
  suspend fun createLabel(
    name: String,
    inheritsToChange: Boolean = true,
  ): Result<UtxoLabel, UtxoMetadataServiceError>

  /**
   * Renames [labelId] and sets its [UtxoLabel.inheritsToChange], with the same name rules as
   * [createLabel]. Keeping the label's name, or changing only its case, is always allowed, even
   * when a label merged in by sync already shares it.
   */
  suspend fun updateLabel(
    labelId: UtxoLabelId,
    name: String,
    inheritsToChange: Boolean,
  ): Result<UtxoLabel, UtxoMetadataServiceError>

  /**
   * Permanently deletes a label and removes it from every UTXO. No-op if the label doesn't exist.
   */
  suspend fun deleteLabel(labelId: UtxoLabelId): Result<Unit, UtxoMetadataServiceError>

  /**
   * Replaces the labels applied to [outPoint] with [labelIds]. Fails without writing anything if
   * any of them doesn't exist.
   */
  suspend fun setLabels(
    outPoint: WalletUtxoOutPoint,
    labelIds: Set<UtxoLabelId>,
  ): Result<Unit, UtxoMetadataServiceError>

  suspend fun setFrozen(
    outPoints: Set<WalletUtxoOutPoint>,
    isFrozen: Boolean,
  ): Result<Unit, UtxoMetadataServiceError>

  /**
   * Emits the active wallet's UTXOs with their labels and freeze state. Emits `null` until wallet
   * data has loaded, or when there is no active account.
   */
  fun walletUtxos(): Flow<Result<WalletUtxos?, UtxoMetadataServiceError>>

  /** Emits an empty set when there is no active account. */
  fun frozenOutPoints(): Flow<Result<Set<WalletUtxoOutPoint>, UtxoMetadataServiceError>>
}

sealed class UtxoMetadataServiceError : Error() {
  /**
   * Deliberately does not carry the raw name to keep customer data out of logs.
   */
  data class InvalidLabel(
    override val message: String,
  ) : UtxoMetadataServiceError()

  data class LabelNotFound(
    val labelId: UtxoLabelId,
  ) : UtxoMetadataServiceError() {
    override val message: String = "UTXO label ${labelId.value} does not exist."
  }

  /**
   * Another label, [existingLabelId], already has the requested name, compared ignoring case.
   *
   * Only local creates and renames are checked. Labels merged in by sync or backup restore can
   * still share a name (e.g. two devices each created "Savings" offline); they are kept as they
   * are, since merges resolve labels by id and must not fail or drop a label over its name.
   */
  data class DuplicateLabelName(
    val existingLabelId: UtxoLabelId,
  ) : UtxoMetadataServiceError() {
    override val message: String = "Another UTXO label (${existingLabelId.value}) has this name."
  }

  data class PersistenceFailed(
    override val cause: Error,
  ) : UtxoMetadataServiceError() {
    override val message: String = "Failed to persist UTXO metadata."
  }

  data object NoActiveAccount : UtxoMetadataServiceError() {
    override val message: String = "No active account to manage UTXO metadata for."
  }
}
