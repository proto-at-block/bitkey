package build.wallet.ui.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import bitkey.ui.framework_public.generated.resources.Res

@Composable
@ReadOnlyComposable
actual fun Res.getVideoResource(fileName: String): String {
  return fileName
}
