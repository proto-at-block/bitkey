package build.wallet.bitcoin.metadata

import com.github.michaelbull.result.Result
import kotlinx.coroutines.flow.Flow

/**
 * Whether the customer has turned coin control on in Settings. While it's on, they can label
 * their coins and choose which ones to spend.
 *
 * This is the customer's choice, stored on this device. It's separate from the feature flag that
 * makes coin control available at all, and it doesn't lock or unlock any coins by itself.
 *
 * Coin locks are backed up with the wallet's metadata, but this choice isn't, so after a restore it
 * reads as off while restored coins are still locked. Don't check this to decide whether coin
 * control is on; use [CoinControlGate], which also counts locked coins and the feature flag.
 */
interface CoinControlPreference {
  /**
   * Emits whether coin control is on. It's off until the customer turns it on, and it reads as off
   * if it can't be read.
   */
  fun isEnabled(): Flow<Boolean>

  suspend fun set(enabled: Boolean): Result<Unit, Error>

  /** Turns coin control off by forgetting the customer's choice. */
  suspend fun clear(): Result<Unit, Error>
}
