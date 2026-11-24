package build.wallet.recovery.sweep.round

import build.wallet.bdk.bindings.BdkTxIn
import build.wallet.bitcoin.fees.Fee
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.metadata.toBdkOutPoint
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.money.BitcoinMoney
import build.wallet.recovery.sweep.SweepPsbt

/**
 * The recovery sweep's id. There's one recovery sweep at a time: its rounds are deleted when it
 * completes or when the destination keyset changes, before another can start.
 */
internal val RECOVERY_SWEEP_ID = SweepId("recovery-sweep")

/** The one coin a per-coin sweep PSBT spends. */
internal fun SweepPsbt.outPoint(): WalletUtxoOutPoint =
  psbt.inputs.single().outpoint.toWalletUtxoOutPoint()

/** Whether this PSBT spends one coin and carries what a saved round needs. */
internal fun SweepPsbt.isPerCoin(): Boolean =
  psbt.inputs.size == 1 && feeRate != null && destinationAddressIndex != null

internal fun SweepPsbt.toRoundTransaction(txIndex: Int) =
  SweepRoundTransaction(
    txIndex = txIndex,
    outPoint = outPoint(),
    sourceKeysetId = sourceKeyset.f8eSpendingKeyset.keysetId,
    txid = BitcoinTransactionId(psbt.id),
    unsignedPsbt = psbt.base64,
    amountSats = psbt.amountSats,
    feeSats = psbt.fee.amount.fractionalUnitValue.longValue().toULong(),
    destinationAddress = destinationAddress,
    destinationAddressIndex = checkNotNull(destinationAddressIndex) {
      "A per-coin sweep PSBT has its destination address index."
    }
  )

/**
 * The saved transaction as a [Psbt] with [base64], its unsigned or server-signed PSBT, so it can be
 * signed or broadcast on a later run. Its vsize is worked out from the round's [feeRate], and it
 * leaves out the outputs, which signing and broadcasting don't read.
 */
internal fun SweepRoundTransaction.toPsbt(
  base64: String,
  feeRate: FeeRate,
) = Psbt(
  id = txid.value,
  base64 = base64,
  fee = Fee(BitcoinMoney.sats(feeSats.toLong())),
  vsize = (feeSats.toFloat() / feeRate.satsPerVByte).toLong(),
  numOfInputs = 1,
  amountSats = amountSats,
  inputs = setOf(BdkTxIn(outPoint.toBdkOutPoint(), sequence = 0u, witness = emptyList()))
)

/**
 * Whether a broadcast failed because the transaction is already in the mempool or in a block.
 * The server signs the same PSBT the same way, so a transaction broadcast before the app saved it
 * is the same transaction, and it counts as broadcast.
 */
internal fun Throwable.isAlreadyBroadcast(): Boolean = hasMessage(ALREADY_BROADCAST_MESSAGES)

private val ALREADY_BROADCAST_MESSAGES = listOf(
  "already in block chain",
  "already in utxo set",
  "txn-already-in-mempool",
  "txn-already-known"
)

/** Whether a broadcast failed because a coin the transaction spends is already spent. */
internal fun Throwable.isInputSpent(): Boolean = hasMessage(listOf("bad-txns-inputs-missingorspent"))

/**
 * Whether a node refused the transaction itself, for example for a fee below its relay policy or a
 * conflict in its mempool, so sending the same bytes again won't help. Check it after
 * [isAlreadyBroadcast] and [isInputSpent], whose messages look the same.
 *
 * Anything else, a timeout or a failure after the transaction went out, is ambiguous, and the same
 * transaction is sent again.
 */
internal fun Throwable.isRefusedByNode(): Boolean = hasMessage(NODE_REFUSAL_MESSAGES)

/**
 * How Electrum servers pass on Bitcoin Core's refusal of a transaction. This is server text, not
 * protocol: electrs prefixes Core's reason with "sendrawtransaction RPC error", and Fulcrum and
 * ElectrumX say "the transaction was rejected by network rules". A server that words it
 * differently is treated as ambiguous, which sends the same transaction again.
 */
private val NODE_REFUSAL_MESSAGES = listOf(
  "sendrawtransaction RPC error",
  "rejected by network rules"
)

private fun Throwable.hasMessage(messages: List<String>): Boolean =
  generateSequence(this) { it.cause }.any { error ->
    val message = error.message.orEmpty()
    messages.any { message.contains(it, ignoreCase = true) }
  }
