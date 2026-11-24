package build.wallet.statemachine.changecommitment

import build.wallet.analytics.events.screen.id.MobilePayEventTrackerScreenId
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel

/** Explains the authorization before opening either generation's NFC prompt. */
data class SecureMobilePayBodyModel(
  val onContinue: () -> Unit,
  override val onBack: () -> Unit,
) : FormBodyModel(
  id = MobilePayEventTrackerScreenId.MOBILE_PAY_ENROLLMENT_EXPLAINER,
  onBack = onBack,
  toolbar = null,
  header = FormHeaderModel(
    headline = "Secure Mobile Pay",
    subline = "Use your Bitkey to authorize your wallet’s change addresses for Mobile Pay. Your spending limit will stay the same."
  ),
  primaryButton = ButtonModel.BitkeyInteractionButtonModel(
    text = "Continue",
    size = ButtonModel.Size.Footer,
    onClick = StandardClick(onContinue)
  ),
  secondaryButton = ButtonModel(
    text = "Cancel",
    size = ButtonModel.Size.Footer,
    treatment = ButtonModel.Treatment.Secondary,
    onClick = StandardClick(onBack)
  )
)
