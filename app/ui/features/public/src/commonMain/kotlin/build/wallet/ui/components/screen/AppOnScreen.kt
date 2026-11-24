package build.wallet.ui.components.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State

/**
 * Whether the app is on screen, as opposed to in the background, where videos pause.
 */
@Composable
internal expect fun rememberIsAppOnScreen(): State<Boolean>
