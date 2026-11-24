package build.wallet.recovery.sweep.round

import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import kotlinx.datetime.Instant
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

val SweepIdMock = SweepId("sweep-id")

const val SWEEP_SOURCE_KEYSET_ID_MOCK = "source-keyset-id"
const val SWEEP_DESTINATION_KEYSET_ID_MOCK = "destination-keyset-id"

/** A distinct outpoint for coin [index]. */
fun sweepOutPointMock(index: Int) =
  WalletUtxoOutPoint(
    txid = BitcoinTransactionId("coin $index".encodeUtf8().sha256().hex()),
    vout = index.toUInt() % 3u
  )

fun sweepRoundTransactionMock(txIndex: Int) =
  SweepRoundTransaction(
    txIndex = txIndex,
    outPoint = sweepOutPointMock(txIndex),
    sourceKeysetId = SWEEP_SOURCE_KEYSET_ID_MOCK,
    txid = BitcoinTransactionId("sweep $txIndex".encodeUtf8().sha256().hex()),
    unsignedPsbt = "psbt-$txIndex",
    amountSats = 100_000uL + txIndex.toULong(),
    feeSats = 500uL,
    destinationAddress = "destination-address-$txIndex",
    destinationAddressIndex = txIndex.toUInt()
  )

fun sweepHardwareSignatureMock(txIndex: Int) =
  SweepHardwareSignature(
    pubkey = "pubkey $txIndex".encodeUtf8(),
    signature = "signature $txIndex".encodeUtf8()
  )

/**
 * A W3 round of [numTransactions] transactions. [payload] defaults to placeholder bytes of one
 * 151-byte record per transaction.
 */
fun w3SweepRoundMock(
  numTransactions: Int,
  sweepId: SweepId = SweepIdMock,
  roundNumber: Int = 1,
  destinationKeysetId: String = SWEEP_DESTINATION_KEYSET_ID_MOCK,
  payload: ByteString = ByteString.of(*ByteArray(numTransactions * 151) { it.toByte() }),
  signedTransactions: Int = 0,
) = SweepRound(
  sweepId = sweepId,
  roundNumber = roundNumber,
  destinationKeysetId = destinationKeysetId,
  feeRate = FeeRate(2f),
  transactions = List(numTransactions) { txIndex ->
    sweepRoundTransactionMock(txIndex).copy(
      hardwareSignature = if (txIndex < signedTransactions) sweepHardwareSignatureMock(txIndex) else null
    )
  },
  w3Round = W3SweepRound(payload = payload),
  createdAt = Instant.fromEpochSeconds(1_700_000_100)
)
