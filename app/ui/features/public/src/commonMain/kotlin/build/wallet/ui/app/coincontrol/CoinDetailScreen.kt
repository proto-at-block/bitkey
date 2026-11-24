package build.wallet.ui.app.coincontrol

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import build.wallet.feature.flags.CoinSlideToLock
import build.wallet.statemachine.coincontrol.detail.CoinDetailBodyModel
import build.wallet.ui.app.core.form.FormScreen

/**
 * The coin detail form. With the padlock on, the fullscreen dots padlock is over it. The padlock
 * follows the slide to lock at the bottom of the form, which it shares a [CoinLockGesture] with.
 */
@Composable
@NonRestartableComposable
fun CoinDetailScreen(
  model: CoinDetailBodyModel,
  modifier: Modifier = Modifier,
) {
  if (model.slideToLock == CoinSlideToLock.SliderAndPadlock) {
    CoinDetailContent(model = model, heldAt = null, modifier = modifier)
  } else {
    FormScreen(model = model, modifier = modifier)
  }
}

/**
 * The coin detail screen with the customer holding the handle [slid] of the way from the coin's
 * end toward the other, from 0 to 1, so snapshots can show the padlock building.
 */
@Composable
@NonRestartableComposable
fun CoinDetailScreenMidSlide(
  model: CoinDetailBodyModel,
  slid: Float,
  modifier: Modifier = Modifier,
) {
  CoinDetailContent(
    model = model,
    heldAt = if (model.isLocked) 1f - slid else slid,
    modifier = modifier
  )
}

@Composable
private fun CoinDetailContent(
  model: CoinDetailBodyModel,
  heldAt: Float?,
  modifier: Modifier = Modifier,
) {
  val gesture = remember {
    CoinLockGesture(initialPosition = if (model.isLocked) 1f else 0f).apply { dragPosition = heldAt }
  }
  CompositionLocalProvider(LocalCoinLockGesture provides gesture) {
    Box(modifier = modifier.fillMaxSize()) {
      FormScreen(model = model)
      CoinLockOverlay(
        isLocked = model.isLocked,
        isConfirmingUnlock = model.isConfirmingUnlock,
        isSaving = model.isLockUpdating,
        gesture = gesture,
        modifier = Modifier.matchParentSize()
      )
    }
  }
}
