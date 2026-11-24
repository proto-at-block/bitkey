package build.wallet.ui.app.core.form

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.core.LabelModel.StringModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.icon.IconImage
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType.*

@Composable
fun UpsellContainer(
  model: FormMainContentModel.Upsell,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier
      .background(WalletTheme.colors.background)
      .clip(RoundedCornerShape(20.dp))
      .border(
        BorderStroke(2.dp, WalletTheme.colors.foreground10),
        RoundedCornerShape(20.dp)
      )
      .padding(16.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    IconImage(
      model = model.iconModel,
      color = WalletTheme.colors.calloutDefaultTrailingIconBackground
    )
    Label(
      model = StringModel(model.title),
      type = Title2,
      treatment = LabelTreatment.Primary
    )
    Label(
      model = StringModel(model.body),
      type = Body3Regular,
      alignment = TextAlign.Center,
      treatment = LabelTreatment.Secondary
    )
    UpsellButtons(
      primaryButton = model.primaryButton,
      secondaryButton = model.secondaryButton,
      sharedLayoutButtons = model.sharedLayoutButtons
    )
  }
}

/**
 * The card's two buttons side by side at half width each, or stacked at full width when either
 * label wouldn't fit on one line at half width, as on small phones, with large text, or in the
 * narrower panes of the unfolded iPhone Duo. [sharedLayoutButtons] count toward that too, but are
 * only measured, never shown.
 */
@Suppress("UnstableCollections")
@Composable
private fun UpsellButtons(
  primaryButton: ButtonModel,
  secondaryButton: ButtonModel,
  sharedLayoutButtons: List<ButtonModel>,
) {
  Layout(
    modifier = Modifier
      .fillMaxWidth()
      .padding(top = 8.dp),
    content = {
      Button(model = primaryButton)
      Button(model = secondaryButton)
      sharedLayoutButtons.forEach {
        Box(modifier = Modifier.clearAndSetSemantics {}) { Button(model = it) }
      }
    }
  ) { measurables, constraints ->
    val width = constraints.maxWidth
    val rowInset = UpsellButtonRowInset.roundToPx()
    val gap = UpsellButtonGap.roundToPx()
    val rowButtonWidth = (width - 2 * rowInset - gap) / 2
    val fitsSideBySide = measurables.all {
      it.maxIntrinsicWidth(Constraints.Infinity) <= rowButtonWidth
    }
    val shownButtons = measurables.take(2)
    if (fitsSideBySide) {
      val placeables = shownButtons.map { it.measure(Constraints.fixedWidth(rowButtonWidth)) }
      layout(width, placeables.maxOf { it.height }) {
        placeables[0].place(rowInset, 0)
        placeables[1].place(rowInset + rowButtonWidth + gap, 0)
      }
    } else {
      val placeables = shownButtons.map { it.measure(Constraints.fixedWidth(width)) }
      layout(width, placeables.sumOf { it.height } + gap) {
        placeables[0].place(0, 0)
        placeables[1].place(0, placeables[0].height + gap)
      }
    }
  }
}

private val UpsellButtonRowInset = 8.dp
private val UpsellButtonGap = 16.dp
