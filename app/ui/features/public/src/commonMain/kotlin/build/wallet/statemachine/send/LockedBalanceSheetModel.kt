package build.wallet.statemachine.send

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import build.wallet.analytics.events.screen.id.SendEventTrackerScreenId
import build.wallet.compose.collections.immutableListOf
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.form.RenderContext
import build.wallet.ui.components.icon.IconImage
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.progress.LinearProgressIndicator
import build.wallet.ui.model.ComposeModel
import build.wallet.ui.model.SheetClosingClick
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.tokens.LabelType
import dev.zacsweers.redacted.annotations.Redacted

/**
 * Sheet opened from the amount screen's "Amount exceeds unlocked balance" line. It explains that
 * locked coins can't be spent and shows how much of the balance is locked.
 *
 * @property lockedAmountText how much of the balance is locked, out of the full balance, such as
 * "$2,000.00 of $32,000.00".
 * @property lockedFraction the locked share of the full balance, from 0 to 1.
 * @property onManageCoins opens the coin list where coins can be unlocked. The "Manage UTXO"
 * button is hidden while this is null.
 */
data class LockedBalanceSheetModel(
  override val onBack: () -> Unit,
  @Redacted
  val lockedAmountText: String,
  val lockedFraction: Float,
  val onManageCoins: (() -> Unit)?,
) : FormBodyModel(
    onBack = onBack,
    toolbar = null,
    header = FormHeaderModel(
      headline = "Amount available",
      subline = "Part of your wallet balance is unavailable for spending due to locked UTXOs. " +
        "You can manage your coins within Settings.",
      alignment = FormHeaderModel.Alignment.LEADING
    ),
    mainContentList = immutableListOf(
      FormMainContentModel.CustomContent(
        item = LockedBalanceModel(
          lockedAmountText = lockedAmountText,
          lockedFraction = lockedFraction
        )
      ),
      FormMainContentModel.Divider
    ),
    primaryButton = ButtonModel(
      text = "Got it",
      size = ButtonModel.Size.Footer,
      onClick = SheetClosingClick(onBack)
    ),
    secondaryButton = onManageCoins?.let {
      ButtonModel(
        text = "Manage UTXO",
        size = ButtonModel.Size.Footer,
        treatment = ButtonModel.Treatment.Secondary,
        onClick = StandardClick(it)
      )
    },
    renderContext = RenderContext.Sheet,
    id = SendEventTrackerScreenId.SEND_LOCKED_BALANCE_INFO_SHEET,
    // The amount screen isn't tracked, for privacy, and this sheet shows part of the balance.
    eventTrackerShouldTrack = false
  )

/**
 * The lock icon, "Locked" with the locked amount, and a bar showing the locked share of the
 * balance.
 */
data class LockedBalanceModel(
  @Redacted
  val lockedAmountText: String,
  val lockedFraction: Float,
) : ComposeModel {
  @Composable
  override fun render(modifier: Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
      IconImage(
        model = IconModel(
          icon = Icon.Lock,
          iconSize = IconSize.Regular
        )
      )
      Spacer(Modifier.height(16.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Label(text = "Locked", type = LabelType.Body2MonoCaps)
        Label(
          text = lockedAmountText,
          type = LabelType.Body4Mono,
          treatment = LabelTreatment.Secondary
        )
      }
      Spacer(Modifier.height(16.dp))
      LinearProgressIndicator(
        progress = lockedFraction,
        height = 28.dp
      )
      Spacer(Modifier.height(16.dp))
    }
  }
}
