package build.wallet.ui.app.account

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import bitkey.ui.framework_public.generated.resources.Res
import build.wallet.ui.compose.getVideoResource

@Composable
@ReadOnlyComposable
internal actual fun chooseAccountAccessHeroVideoResource(wide: Boolean): String {
  return Res.getVideoResource(if (wide) "bitkey_w3_homepage_16x9" else "bitkey_w3_homepage_9x16_150")
}
