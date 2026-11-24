package build.wallet.bitcoin.metadata

import kotlinx.coroutines.flow.Flow

/**
 * Whether coin control is on for the customer. Everything coin control shows or lets them do,
 * such as choosing coins to send or locking a coin, checks this rather than the feature flag.
 *
 * Coin control is on when the feature flag is on and either:
 * - the customer turned it on in Settings ([CoinControlPreference]), or
 * - the active account has a locked coin.
 *
 * The preference is stored only on this device and reads as off until the customer sets it, so
 * locks restored from a backup, or set before the preference existed, would otherwise sit behind
 * a switch that reads off. Turning coin control off in Settings unlocks every coin first, so once
 * the customer turns it off, it stays off.
 *
 * Locks that can't be read count as none, the same as Settings shows.
 */
interface CoinControlGate {
  /** Emits whether coin control is on, and again whenever that changes. */
  fun isOn(): Flow<Boolean>

  /** Whether coin control is on right now. */
  suspend fun isOnNow(): Boolean
}
