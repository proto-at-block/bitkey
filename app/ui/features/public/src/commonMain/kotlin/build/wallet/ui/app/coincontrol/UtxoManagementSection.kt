package build.wallet.ui.app.coincontrol

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.coincontrol.management.UtxoManagementSectionModel
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.icon.IconImage
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.switch.Switch
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType

/**
 * One section of the UTXO management screen: a dot icon, a title in mono capitals with an
 * optional switch beside it, a description, and an optional button under it.
 */
@Composable
fun UtxoManagementSection(
  model: UtxoManagementSectionModel,
  modifier: Modifier = Modifier,
) {
  Column(modifier = modifier.padding(top = 8.dp)) {
    IconImage(
      model = IconModel(icon = model.icon, iconSize = IconSize.Regular),
      color = WalletTheme.colors.foreground
    )
    Spacer(modifier = Modifier.height(16.dp))
    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Label(
        text = model.title,
        type = LabelType.Body2MonoCaps,
        modifier = Modifier.weight(1F).semantics { heading() }
      )
      model.switch?.let { switch ->
        Switch(
          model = switch,
          modifier = Modifier.semantics {
            contentDescription = model.title
            // The switch only reacts to taps, so screen readers need their own way to toggle it.
            if (switch.enabled && switch.interactionsEnabled) {
              onClick {
                switch.onCheckedChange(!switch.checked)
                true
              }
            }
          }
        )
      }
    }
    Spacer(modifier = Modifier.height(8.dp))
    Label(
      text = model.body,
      type = LabelType.Body3Regular,
      treatment = LabelTreatment.Secondary
    )
    model.button?.let { button ->
      Spacer(modifier = Modifier.height(16.dp))
      Button(model = button)
    }
  }
}
