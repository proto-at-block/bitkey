package build.wallet.bitcoin.wallet

/**
 * Errors that can occur during wallet operations in [SpendingWalletV2Impl].
 */
sealed class SpendingWalletV2Error : Error() {
  /**
   * Failed to synchronize wallet with the blockchain.
   */
  data class SyncFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * Failed to generate or retrieve a new address.
   */
  data class AddressGenerationFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * Failed to peek an address at the specified index.
   */
  data class AddressPeekFailed(
    val index: UInt,
    override val cause: Throwable,
  ) : SpendingWalletV2Error()

  /**
   * Failed to reveal an address at the specified index.
   */
  data class AddressRevealFailed(
    val index: UInt,
    override val cause: Throwable,
  ) : SpendingWalletV2Error()

  /**
   * Failed to retrieve the last unused address.
   */
  data class LastUnusedAddressFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * Failed to check if an address or script belongs to this wallet.
   */
  data class IsMineCheckFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * Failed to retrieve wallet balance.
   */
  data class BalanceRetrievalFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * Failed to retrieve wallet transactions.
   */
  data class TransactionsRetrievalFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * Failed to retrieve unspent outputs (UTXOs).
   */
  data class UnspentOutputsRetrievalFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * BDK2 returned wallet data that is not complete enough to show Money Home after first sync.
   */
  data object InitialSyncDataIncomplete : SpendingWalletV2Error()

  /**
   * Failed to sign a PSBT.
   */
  data class PsbtSigningFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * The requested operation is not yet implemented.
   */
  data class NotImplemented(val operation: String) : SpendingWalletV2Error()

  /**
   * The wallet descriptor's network does not match the app's configured network.
   */
  data class NetworkMismatch(
    val walletNetwork: String,
    val appNetwork: String,
  ) : SpendingWalletV2Error()

  /**
   * The provided fee rate is invalid (not finite or not positive).
   */
  data class InvalidFeeRate(val satsPerVByte: Float) : SpendingWalletV2Error()

  /**
   * Failed to persist wallet state after a state-changing operation.
   * This can occur after PSBT creation when change addresses are generated.
   */
  data class PersistFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * The transaction would spend frozen UTXOs. Only [CoinSelectionStrategy.IncludeFrozen] builds,
   * and manual selections with [CoinSelectionStrategy.ManuallySelected.includeFrozen] set, can
   * spend them.
   */
  data class FrozenUtxosSpent(val frozenInputCount: Int) : SpendingWalletV2Error()

  /**
   * The fee bump would replace a transaction with frozen outputs, or evict an unconfirmed
   * descendant with frozen outputs. A replacement gives those outputs new outpoints, which
   * aren't frozen, and can spend part of their value on the higher fee.
   */
  data class FrozenOutputsReplaced(val frozenOutputCount: Int) : SpendingWalletV2Error()

  /**
   * Freeze states couldn't be read, so the wallet can't tell which UTXOs to leave out.
   */
  data class FrozenUtxosUnavailable(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * Failed to mark a PSBT's change indices used before publishing it.
   */
  data class ReserveChangeFailed(override val cause: Throwable) : SpendingWalletV2Error()

  /**
   * Failed to add a just-published transaction to the local wallet state.
   */
  data class RecordBroadcastTransactionFailed(override val cause: Throwable) : SpendingWalletV2Error()
}
