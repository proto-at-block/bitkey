package build.wallet.bitcoin.wallet

import build.wallet.bdk.bindings.BdkError
import build.wallet.bitcoin.bdk.*
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.transactions.*
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.catchingResult
import build.wallet.logging.logWarn
import build.wallet.money.BitcoinMoney
import com.github.michaelbull.result.*
import uniffi.bdk.*
import uniffi.bdk.Psbt as BdkV2Psbt
import uniffi.bdk.Wallet as BdkV2Wallet

// Stateless helpers for SpendingWalletV2Impl, kept out of the class so it stays under detekt's
// LargeClass limit.

internal fun BdkV2Wallet.txDetailsFromCanonicalTx(
  canonicalTx: CanonicalTx,
  txid: Txid,
): TxDetails {
  logWarn { "BDK2 transaction details missing; deriving from canonical transaction" }
  val sentAndReceived = sentAndReceived(canonicalTx.transaction)
  val fee = catchingResult { calculateFee(canonicalTx.transaction) }.getOr(null)
  val sentSats = sentAndReceived.sent.toSat().toLong()
  val receivedSats = sentAndReceived.received.toSat().toLong()
  return TxDetails(
    txid = txid,
    sent = sentAndReceived.sent,
    received = sentAndReceived.received,
    fee = fee,
    feeRate = null,
    balanceDelta = receivedSats - sentSats,
    chainPosition = canonicalTx.chainPosition,
    tx = canonicalTx.transaction
  )
}

internal fun logPsbtCreationFailureIfNeeded(
  method: String,
  result: Result<Psbt, Throwable>,
) {
  if (result.isErr) {
    val errorName = result.error::class.simpleName ?: "UnknownError"
    logWarn { "BDK2 PSBT creation failed (method=$method, error=$errorName)" }
  }
}

internal fun PsbtConstructionMethod.psbtLogLabel(): String =
  when (this) {
    is PsbtConstructionMethod.Regular -> "regular"
    is PsbtConstructionMethod.DrainAllFromUtxos -> "drain"
    is PsbtConstructionMethod.FeeBump -> "fee_bump"
    is PsbtConstructionMethod.FeeBumpWithDrain -> "fee_bump_with_drain"
    is PsbtConstructionMethod.Cpfp -> "cpfp"
  }

internal fun BdkV2Psbt.toPsbt(wallet: BdkV2Wallet): Psbt {
  val feeSats = fee()
  val tx = extractTx()
  val txid = tx.computeTxid().toString()

  val amountSats = tx.output()
    .filter { !wallet.isMine(it.scriptPubkey) }
    .sumOf { it.value.toSat() }

  return Psbt(
    id = txid,
    base64 = serialize(),
    fee = Fee(amount = BitcoinMoney.sats(feeSats.toLong())),
    vsize = tx.vsize().toLong(),
    numOfInputs = tx.input().size,
    amountSats = amountSats,
    inputs = tx.input().map { it.toBdkTxIn() }.toSet(),
    outputs = tx.output().map { it.toBdkTxOut() }.toSet()
  )
}

internal fun Throwable.toPsbtConversionError(): BdkError =
  when (this) {
    is PsbtException.MissingUtxo ->
      BdkError.Psbt(this, "PSBT is missing input UTXO data. Sync wallet and retry.")
    is ExtractTxException.MissingInputValue ->
      BdkError.Psbt(this, "PSBT inputs are missing value information. Sync wallet and retry.")
    else -> toBdkError()
  }

internal fun validateFeePolicy(feePolicy: FeePolicy): SpendingWalletV2Error.InvalidFeeRate? {
  if (feePolicy is FeePolicy.Rate) {
    val satsPerVb = feePolicy.feeRate.satsPerVByte
    if (!satsPerVb.isFinite() || satsPerVb <= 0f) {
      return SpendingWalletV2Error.InvalidFeeRate(satsPerVb)
    }
  }
  return null
}
