package build.wallet.ui.app.account

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable

/**
 * The Welcome hero video. [wide] asks for the landscape cut used across both halves of the
 * unfolded iPhone Duo; platforms without one return the portrait video.
 */
@Composable
@ReadOnlyComposable
internal expect fun chooseAccountAccessHeroVideoResource(wide: Boolean = false): String
