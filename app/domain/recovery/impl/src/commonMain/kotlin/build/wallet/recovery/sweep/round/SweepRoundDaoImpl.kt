package build.wallet.recovery.sweep.round

import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.database.BitkeyDatabaseProvider
import build.wallet.database.sqldelight.SweepRoundEntity
import build.wallet.database.sqldelight.SweepRoundQueries
import build.wallet.database.sqldelight.SweepRoundTransactionEntity
import build.wallet.db.DbError
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.sqldelight.awaitTransactionWithResult
import com.github.michaelbull.result.Result
import kotlinx.datetime.Instant

@BitkeyInject(AppScope::class)
class SweepRoundDaoImpl(
  private val databaseProvider: BitkeyDatabaseProvider,
) : SweepRoundDao {
  override suspend fun saveRound(round: SweepRound): Result<Unit, DbError> =
    queries().awaitTransactionWithResult {
      val roundNumber = round.roundNumber.toLong()
      insertRound(
        sweepId = round.sweepId,
        roundNumber = roundNumber,
        destinationKeysetId = round.destinationKeysetId,
        feeRateSatsPerVByte = round.feeRate.satsPerVByte.toDouble(),
        w3Payload = round.w3Round?.payload,
        w3UploadStarted = round.w3Round?.uploadStarted ?: false,
        w3ChunksAcknowledged = round.w3Round?.chunksAcknowledged?.toLong() ?: 0L,
        w3ApprovalRequested = round.w3Round?.approvalRequested ?: false,
        createdAt = round.createdAt
      )
      round.transactions.forEach { tx ->
        insertRoundTransaction(
          sweepId = round.sweepId,
          roundNumber = roundNumber,
          txIndex = tx.txIndex.toLong(),
          inputTxid = tx.outPoint.txid,
          inputVout = tx.outPoint.vout.toLong(),
          sourceKeysetId = tx.sourceKeysetId,
          txid = tx.txid,
          unsignedPsbt = tx.unsignedPsbt,
          amountSats = tx.amountSats.toLong(),
          feeSats = tx.feeSats.toLong(),
          destinationAddress = tx.destinationAddress,
          destinationAddressIndex = tx.destinationAddressIndex.toLong(),
          hardwarePubkey = tx.hardwareSignature?.pubkey,
          hardwareSignature = tx.hardwareSignature?.signature,
          serverSignedPsbt = tx.serverSignedPsbt,
          broadcastAt = tx.broadcastAt,
          supersededAt = tx.supersededAt
        )
      }
    }

  override suspend fun getRounds(sweepId: SweepId): Result<List<SweepRound>, DbError> =
    queries().awaitTransactionWithResult {
      getRounds(sweepId).executeAsList().map { entity -> readRound(entity) }
    }

  override suspend fun getLatestRound(sweepId: SweepId): Result<SweepRound?, DbError> =
    queries().awaitTransactionWithResult {
      getLatestRound(sweepId).executeAsOneOrNull()?.let { entity -> readRound(entity) }
    }

  override suspend fun deleteRound(
    sweepId: SweepId,
    roundNumber: Int,
  ): Result<Unit, DbError> =
    queries().awaitTransactionWithResult { deleteRound(sweepId, roundNumber.toLong()) }

  override suspend fun deleteSweep(sweepId: SweepId): Result<Unit, DbError> =
    queries().awaitTransactionWithResult { deleteSweep(sweepId) }

  override suspend fun setW3Progress(
    sweepId: SweepId,
    roundNumber: Int,
    uploadStarted: Boolean,
    chunksAcknowledged: Int,
    approvalRequested: Boolean,
  ): Result<Unit, DbError> =
    queries().awaitTransactionWithResult {
      val payload = getRounds(sweepId).executeAsList()
        .firstOrNull { entity -> entity.roundNumber == roundNumber.toLong() }
        ?.w3Payload
      // An invalid count fails here instead of leaving a round that can't be read back.
      if (payload != null) {
        val totalChunks = W3SweepRound(payload).totalChunks
        require(chunksAcknowledged in 0..totalChunks) {
          "chunksAcknowledged must be between 0 and $totalChunks."
        }
      }
      setW3Progress(
        w3UploadStarted = uploadStarted,
        w3ChunksAcknowledged = chunksAcknowledged.toLong(),
        w3ApprovalRequested = approvalRequested,
        sweepId = sweepId,
        roundNumber = roundNumber.toLong()
      )
    }

  override suspend fun saveHardwareSignatures(
    sweepId: SweepId,
    roundNumber: Int,
    signatures: Map<Int, SweepHardwareSignature>,
  ): Result<Unit, DbError> =
    queries().awaitTransactionWithResult {
      signatures.forEach { (txIndex, signature) ->
        setHardwareSignature(
          hardwarePubkey = signature.pubkey,
          hardwareSignature = signature.signature,
          sweepId = sweepId,
          roundNumber = roundNumber.toLong(),
          txIndex = txIndex.toLong()
        )
      }
    }

  override suspend fun saveServerSignedPsbts(
    sweepId: SweepId,
    roundNumber: Int,
    psbts: Map<Int, String>,
  ): Result<Unit, DbError> =
    queries().awaitTransactionWithResult {
      psbts.forEach { (txIndex, psbt) ->
        setServerSignedPsbt(psbt, sweepId, roundNumber.toLong(), txIndex.toLong())
      }
    }

  override suspend fun setBroadcast(
    sweepId: SweepId,
    roundNumber: Int,
    txIndex: Int,
    broadcastAt: Instant,
  ): Result<Unit, DbError> =
    queries().awaitTransactionWithResult {
      setBroadcast(broadcastAt, sweepId, roundNumber.toLong(), txIndex.toLong())
    }

  override suspend fun setSuperseded(
    sweepId: SweepId,
    roundNumber: Int,
    txIndex: Int,
    supersededAt: Instant,
  ): Result<Unit, DbError> =
    queries().awaitTransactionWithResult {
      setSuperseded(supersededAt, sweepId, roundNumber.toLong(), txIndex.toLong())
    }

  private suspend fun queries(): SweepRoundQueries = databaseProvider.database().sweepRoundQueries

  private fun SweepRoundQueries.readRound(entity: SweepRoundEntity): SweepRound =
    SweepRound(
      sweepId = entity.sweepId,
      roundNumber = entity.roundNumber.toInt(),
      destinationKeysetId = entity.destinationKeysetId,
      feeRate = FeeRate(entity.feeRateSatsPerVByte.toFloat()),
      transactions = getRoundTransactions(entity.sweepId, entity.roundNumber).executeAsList()
        .map { it.toTransaction() },
      w3Round = entity.w3Payload?.let { payload ->
        W3SweepRound(
          payload = payload,
          uploadStarted = entity.w3UploadStarted,
          chunksAcknowledged = entity.w3ChunksAcknowledged.toInt(),
          approvalRequested = entity.w3ApprovalRequested
        )
      },
      createdAt = entity.createdAt
    )

  private fun SweepRoundTransactionEntity.toTransaction(): SweepRoundTransaction {
    val pubkey = hardwarePubkey
    val signature = hardwareSignature
    return SweepRoundTransaction(
      txIndex = txIndex.toInt(),
      outPoint = WalletUtxoOutPoint(inputTxid, inputVout.toUInt()),
      sourceKeysetId = sourceKeysetId,
      txid = txid,
      unsignedPsbt = unsignedPsbt,
      amountSats = amountSats.toULong(),
      feeSats = feeSats.toULong(),
      destinationAddress = destinationAddress,
      destinationAddressIndex = destinationAddressIndex.toUInt(),
      hardwareSignature = if (pubkey != null && signature != null) {
        SweepHardwareSignature(pubkey, signature)
      } else {
        null
      },
      serverSignedPsbt = serverSignedPsbt,
      broadcastAt = broadcastAt,
      supersededAt = supersededAt
    )
  }
}
