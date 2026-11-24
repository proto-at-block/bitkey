package build.wallet.statemachine.walletmigration

import build.wallet.analytics.events.screen.id.WalletMigrationEventTrackerScreenId
import build.wallet.compose.collections.immutableListOf
import build.wallet.statemachine.core.LabelModel.StringModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormScreenLayoutModel
import build.wallet.ui.model.toolbar.ToolbarTitleModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.model.toolbar.ToolbarModel

/**
 * "Set up your new Bitkey" screen.
 * Shown before pairing; the new Bitkey doesn't need to be set up yet.
 */
data class W3UpgradeDeviceReadyBodyModel(
  override val onBack: (() -> Unit)?,
  val onYes: () -> Unit,
  val onNo: () -> Unit,
  val step: Int = 1,
  val totalSteps: Int = 4,
) : FormBodyModel(
    id = WalletMigrationEventTrackerScreenId.W3_UPGRADE_DEVICE_READY,
    onBack = onBack,
    toolbar = ToolbarModel(
      leadingAccessory = onBack?.let {
        ToolbarAccessoryModel.IconAccessory.CloseAccessory(onClick = onBack)
      },
      title = ToolbarTitleModel.Large(
        eyebrow = w3UpgradeStepEyebrow(step, totalSteps),
        title = "Set up your new Bitkey"
      )
    ),
    formScreenLayout = FormScreenLayoutModel.LargeTitle(scrollable = false),
    header = FormHeaderModel(
      headline = null,
      sublineModel = StringModel(
        "We'll walk you through pairing your new Bitkey with this app. It doesn't need to be set up yet."
      )
    ),
    mainContentList = immutableListOf(),
    primaryButton = ButtonModel(
      text = "Set up new Bitkey",
      size = ButtonModel.Size.Footer,
      treatment = ButtonModel.Treatment.Primary,
      onClick = StandardClick(onYes)
    ),
    secondaryButton = ButtonModel(
      text = "I don't have a new Bitkey",
      size = ButtonModel.Size.Footer,
      treatment = ButtonModel.Treatment.Secondary,
      onClick = StandardClick(onNo)
    )
  )
