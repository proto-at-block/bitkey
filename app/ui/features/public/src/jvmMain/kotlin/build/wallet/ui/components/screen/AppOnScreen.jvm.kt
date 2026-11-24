package build.wallet.ui.components.screen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember

@Composable
internal actual fun rememberIsAppOnScreen(): State<Boolean> = remember { mutableStateOf(true) }
