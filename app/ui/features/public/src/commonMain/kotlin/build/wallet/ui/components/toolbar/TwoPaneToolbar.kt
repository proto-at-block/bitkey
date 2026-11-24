package build.wallet.ui.components.toolbar

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Dp
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.model.toolbar.ToolbarModel

/**
 * Draws [toolbar] over [panes], so full-bleed media can run behind it. [panes] gets the toolbar's
 * height to keep everything else below it.
 */
@Composable
internal fun ToolbarOverPanes(
  modifier: Modifier = Modifier,
  toolbar: @Composable () -> Unit,
  panes: @Composable (toolbarHeight: Dp) -> Unit,
) {
  SubcomposeLayout(modifier = modifier) { constraints ->
    val looseConstraints = constraints.copy(minWidth = 0, minHeight = 0)
    val toolbarPlaceables = subcompose("toolbar", toolbar).map { it.measure(looseConstraints) }
    val toolbarHeight = toolbarPlaceables.maxOfOrNull { it.height } ?: 0
    val panesPlaceables = subcompose("panes") { panes(toolbarHeight.toDp()) }
      .map { it.measure(constraints) }
    layout(constraints.maxWidth, constraints.maxHeight) {
      panesPlaceables.forEach { it.place(0, 0) }
      toolbarPlaceables.forEach { it.place(0, 0) }
    }
  }
}

/**
 * Toolbar for the two-pane layouts, above both panes and aligned with their outer edges. Always
 * reserves the top system bar inset so both panes start on the same line with or without a
 * toolbar.
 */
@Composable
internal fun TwoPaneToolbar(toolbarModel: ToolbarModel?) {
  Box(
    modifier = Modifier
      .windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top))
      .padding(top = collapsibleToolbarTopPadding())
      .fillMaxWidth()
      .wrapContentWidth(Alignment.CenterHorizontally)
      .widthIn(max = AdaptiveLayout.TwoPaneMaxWidth)
      .padding(horizontal = AdaptiveLayout.OuterPadding)
  ) {
    toolbarModel?.let {
      Toolbar(
        model = it,
        showDesignSystemChrome = false
      )
    }
  }
}
