package build.wallet.bitcoin.metadata

import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.transactions.BitcoinTransaction
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.bitcoin.utxo.walletUtxosOf
import build.wallet.time.ClockFake
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlin.time.Duration.Companion.milliseconds

class UtxoMetadataServiceFake : UtxoMetadataService {
  private val clock = ClockFake()
  private var nextLabelId = 0

  private val labelsById = MutableStateFlow<Map<UtxoLabelId, UtxoLabel>>(emptyMap())
  private val assignedLabelIds =
    MutableStateFlow<Map<WalletUtxoOutPoint, Set<UtxoLabelId>>>(emptyMap())
  private val frozen = MutableStateFlow<Set<WalletUtxoOutPoint>>(emptySet())

  /** The wallet's UTXOs, or `null` until wallet data has loaded. */
  val utxos = MutableStateFlow<List<BdkUtxo>?>(null)
  val transactions = MutableStateFlow<List<BitcoinTransaction>>(emptyList())

  var editError: UtxoMetadataServiceError? = null
  var readError: UtxoMetadataServiceError? = null

  /**
   * Coins locked again right after an unlock, as a background sync can. Each unlock takes the next
   * set, if there is one.
   */
  val locksAfterUnlocks = ArrayDeque<Set<WalletUtxoOutPoint>>()

  override fun labels(): Flow<Result<List<UtxoLabel>, UtxoMetadataServiceError>> =
    labelsById.map { labels -> readResult { labels.values.sortedWith(UtxoLabel.creationOrder) } }

  override suspend fun createLabel(
    name: String,
    inheritsToChange: Boolean,
  ): Result<UtxoLabel, UtxoMetadataServiceError> {
    editError?.let { return Err(it) }
    val normalizedName = UtxoLabel.normalizeName(name)
    if (normalizedName.isErr) return Err(normalizedName.error)
    labelWithName(normalizedName.value, excluding = null)?.let {
      return Err(UtxoMetadataServiceError.DuplicateLabelName(it.id))
    }
    val now = clock.now()
    val label = UtxoLabel(
      id = UtxoLabelId("label-${nextLabelId++}"),
      name = normalizedName.value,
      inheritsToChange = inheritsToChange,
      createdAt = now,
      updatedAt = now
    )
    labelsById.value += (label.id to label)
    return Ok(label)
  }

  override suspend fun updateLabel(
    labelId: UtxoLabelId,
    name: String,
    inheritsToChange: Boolean,
  ): Result<UtxoLabel, UtxoMetadataServiceError> {
    editError?.let { return Err(it) }
    val normalizedName = UtxoLabel.normalizeName(name)
    if (normalizedName.isErr) return Err(normalizedName.error)
    val existing = labelsById.value[labelId]
      ?: return Err(UtxoMetadataServiceError.LabelNotFound(labelId))
    if (!existing.name.equals(normalizedName.value, ignoreCase = true)) {
      labelWithName(normalizedName.value, excluding = labelId)?.let {
        return Err(UtxoMetadataServiceError.DuplicateLabelName(it.id))
      }
    }
    if (existing.name == normalizedName.value && existing.inheritsToChange == inheritsToChange) {
      return Ok(existing)
    }
    val label = existing.copy(
      name = normalizedName.value,
      inheritsToChange = inheritsToChange,
      updatedAt = maxOf(clock.now(), existing.updatedAt + 1.milliseconds)
    )
    labelsById.value += (labelId to label)
    return Ok(label)
  }

  override suspend fun deleteLabel(labelId: UtxoLabelId): Result<Unit, UtxoMetadataServiceError> {
    editError?.let { return Err(it) }
    labelsById.value -= labelId
    assignedLabelIds.value = assignedLabelIds.value.mapValues { (_, ids) -> ids - labelId }
    return Ok(Unit)
  }

  override suspend fun setLabels(
    outPoint: WalletUtxoOutPoint,
    labelIds: Set<UtxoLabelId>,
  ): Result<Unit, UtxoMetadataServiceError> {
    editError?.let { return Err(it) }
    labelIds.firstOrNull { it !in labelsById.value }?.let {
      return Err(UtxoMetadataServiceError.LabelNotFound(it))
    }
    assignedLabelIds.value += (outPoint to labelIds)
    return Ok(Unit)
  }

  override suspend fun setFrozen(
    outPoints: Set<WalletUtxoOutPoint>,
    isFrozen: Boolean,
  ): Result<Unit, UtxoMetadataServiceError> {
    editError?.let { return Err(it) }
    frozen.value = if (isFrozen) frozen.value + outPoints else frozen.value - outPoints
    if (!isFrozen) locksAfterUnlocks.removeFirstOrNull()?.let { frozen.value += it }
    return Ok(Unit)
  }

  override fun walletUtxos(): Flow<Result<WalletUtxos?, UtxoMetadataServiceError>> =
    combine(
      utxos,
      transactions,
      labelsById,
      assignedLabelIds,
      frozen
    ) { walletUtxos, walletTransactions, labels, assigned, frozen ->
      readResult {
        walletUtxos?.let {
          walletUtxosOf(
            utxos = it,
            transactions = walletTransactions,
            labels = labels.values.toList(),
            labelAssignments = assigned.flatMap { (outPoint, labelIds) ->
              labelIds.map { labelId ->
                UtxoLabelAssignment(outPoint, labelId, isAssigned = true, updatedAt = clock.now())
              }
            },
            freezeStates = frozen.map {
              UtxoFreezeState(it, isFrozen = true, updatedAt = clock.now())
            }
          )
        }
      }
    }

  override fun frozenOutPoints(): Flow<Result<Set<WalletUtxoOutPoint>, UtxoMetadataServiceError>> =
    frozen.map { readResult { it } }

  private fun labelWithName(
    name: String,
    excluding: UtxoLabelId?,
  ): UtxoLabel? =
    labelsById.value.values
      .sortedWith(UtxoLabel.creationOrder)
      .firstOrNull { it.id != excluding && it.name.equals(name, ignoreCase = true) }

  private fun <T> readResult(value: () -> T): Result<T, UtxoMetadataServiceError> =
    when (val error = readError) {
      null -> Ok(value())
      else -> Err(error)
    }

  fun reset() {
    clock.reset()
    nextLabelId = 0
    labelsById.value = emptyMap()
    assignedLabelIds.value = emptyMap()
    frozen.value = emptySet()
    utxos.value = null
    transactions.value = emptyList()
    editError = null
    readError = null
    locksAfterUnlocks.clear()
  }
}
