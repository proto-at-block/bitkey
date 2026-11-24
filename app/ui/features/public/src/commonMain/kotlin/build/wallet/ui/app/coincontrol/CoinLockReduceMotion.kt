package build.wallet.ui.app.coincontrol

import androidx.compose.runtime.Composable

/**
 * Whether the customer asked their phone for less motion: Reduce Motion on iOS, or Remove
 * animations on Android. The slide to lock's padlock follows the customer's finger directly, so
 * Compose's own animation scaling doesn't calm it.
 */
@Composable
internal expect fun rememberCoinLockReduceMotion(): Boolean
