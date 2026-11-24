package build.wallet.ui.components.coachmark

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.zIndex
import build.wallet.ui.model.coachmark.CoachmarkModel

/**
 * Presenter composable to help display a popover coachmark (Coachmark.kt)
 * @param model The model to use to display the coachmark.
 * @param modifier Modifier applied to the coachmark, e.g. to position it.
 * @param alignment Where to align the coachmark within the presenter, which fills its parent.
 */
// The presenter fills its parent; modifier positions the coachmark inside it.
@Suppress("ModifierNotUsedAtRoot")
@Composable
fun CoachmarkPresenter(
  model: CoachmarkModel,
  modifier: Modifier = Modifier,
  alignment: Alignment = Alignment.TopStart,
) {
  Box(
    modifier =
      Modifier
        .fillMaxSize()
        .zIndex(Float.MAX_VALUE)
        .background(Color.Transparent),
    contentAlignment = alignment
  ) {
    Coachmark(
      modifier = modifier,
      model = model
    )
  }
}
