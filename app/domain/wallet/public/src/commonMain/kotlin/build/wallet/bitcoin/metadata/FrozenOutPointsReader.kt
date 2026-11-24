package build.wallet.bitcoin.metadata

import build.wallet.bdk.bindings.BdkOutPoint
import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Reads which outpoints the active account has frozen, so that automatic spends leave them alone.
 *
 * The spending wallet and consolidation read freeze states through this rather than
 * `UtxoMetadataService`, which depends on `BitcoinWalletService` and so on the spending wallet.
 */
interface FrozenOutPointsReader {
  /**
   * Emits the active account's frozen outpoints, and again whenever they, the active account or
   * coin control's flag change. Emits an empty set without reading freeze states when coin control
   * is off, so that freezes take no effect and can't fail a spend, and when there is no active
   * account. Emits an error if the account or its freeze states can't be read, so that callers can
   * fail closed rather than treat every coin as unfrozen.
   *
   * Txids are lowercase, as BDK renders them. Outpoints that have since been spent may be included,
   * and so may outpoints with malformed txids from a corrupted backup; neither matches a wallet
   * UTXO.
   */
  fun frozenOutPointsUpdates(): Flow<Result<Set<BdkOutPoint>, Error>>

  /**
   * Returns the active account's frozen outpoints, as [frozenOutPointsUpdates] currently emits
   * them.
   */
  suspend fun frozenOutPoints(): Result<Set<BdkOutPoint>, Error> = frozenOutPointsUpdates().first()
}
