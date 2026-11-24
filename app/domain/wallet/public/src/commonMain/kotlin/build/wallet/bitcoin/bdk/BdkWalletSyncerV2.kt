package build.wallet.bitcoin.bdk

import build.wallet.bdk.bindings.BdkError
import build.wallet.bitcoin.BitcoinNetworkType
import com.github.michaelbull.result.Result
import uniffi.bdk.Persister
import uniffi.bdk.Wallet

/**
 * Syncs a BDK v2 wallet against the blockchain.
 */
interface BdkWalletSyncerV2 {
  /**
   * @param lookahead how many unrevealed addresses per keychain an incremental sync checks beyond
   * the revealed ones, to find payments to addresses this install never revealed. Has no effect on
   * a full scan. BDK ignores payments past the wallet's own lookahead, so it must not exceed
   * [WIDE_SYNC_LOOKAHEAD], which is what wallets are opened with.
   */
  suspend fun sync(
    bdkWallet: Wallet,
    persister: Persister,
    networkType: BitcoinNetworkType,
    forceFullScan: Boolean = false,
    lookahead: UInt = PERIODIC_SYNC_LOOKAHEAD,
  ): Result<Unit, BdkError>

  companion object {
    /**
     * Lookahead for the frequent background syncs. Checks 2 × 25 extra scripts, a fraction of one
     * Electrum batch.
     */
    const val PERIODIC_SYNC_LOOKAHEAD: UInt = 25u

    /**
     * Lookahead for the syncs on launch and when the app returns to the foreground. Checks
     * 2 × 200 extra scripts, which is 4 more batches of 100.
     *
     * Addresses are handed out every time the receive screen opens, so the gap between the last
     * paid address and the last handed out has no real bound, and a wider window covers more of
     * it. It is also the lookahead BDK2 wallets are opened with.
     */
    const val WIDE_SYNC_LOOKAHEAD: UInt = 200u
  }
}
