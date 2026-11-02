package build.wallet.statemachine.partnerships.transferlink

import build.wallet.analytics.events.screen.id.PartnershipsEventTrackerScreenId
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize

/**
 * Informs the customer that sharing an address with a partner requires a full Bitkey wallet
 * (app + hardware). Shown when a partner transfer link is opened without a full account.
 */
data class PartnerTransferLinkRequiresFullAccountBodyModel(
  val onDismiss: () -> Unit,
) : FormBodyModel(
    id = PartnershipsEventTrackerScreenId.PARTNER_TRANSFER_LINK_REQUIRES_FULL_ACCOUNT,
    onBack = onDismiss,
    toolbar = null,
    header = FormHeaderModel(
      headline = "A Bitkey wallet is required",
      subline = "To share an address, set up a Bitkey wallet with a Bitkey hardware device first.",
      iconModel = IconModel(Icon.LargeIconWarningFilled, IconSize.Avatar)
    ),
    primaryButton = ButtonModel(
      text = "Got it",
      size = ButtonModel.Size.Footer,
      treatment = ButtonModel.Treatment.Primary,
      onClick = StandardClick(onDismiss)
    )
  )

/**
 * Modal screen wrapper shared by every state machine that presents
 * [PartnerTransferLinkRequiresFullAccountBodyModel].
 */
fun PartnerTransferLinkRequiresFullAccountScreenModel(onDismiss: () -> Unit): ScreenModel =
  PartnerTransferLinkRequiresFullAccountBodyModel(onDismiss = onDismiss).asModalScreen()
