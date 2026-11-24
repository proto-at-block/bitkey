package build.wallet.statemachine.coincontrol.management

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.form.FormMainContentModel.DataList
import build.wallet.statemachine.core.form.RenderContext
import build.wallet.ui.app.coincontrol.UtxoManagementSection
import build.wallet.ui.model.ComposeModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Size.Compact
import build.wallet.ui.model.button.ButtonModel.Size.Footer
import build.wallet.ui.model.button.ButtonModel.Treatment.PrimaryDestructive
import build.wallet.ui.model.button.ButtonModel.Treatment.Secondary
import build.wallet.ui.model.switch.SwitchModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import kotlinx.collections.immutable.toImmutableList

/**
 * The UTXO management screen, following the coin control Figma's "UTXO management" screen with
 * design system parts:
 *
 * - Header: "UTXO management" and what the screen is for.
 * - Consolidation: a dot icon, title, description and a "Start consolidation" button.
 * - Coin control: a dot icon, title with the on/off switch, and description.
 * - While coin control is saved as on, a "Your UTXOs" row with the coin count, which opens the
 *   coin list, and a "Labels" row with the label count.
 *
 * @property isConsolidationAvailable whether consolidation can start. It can't in some limited
 * modes, such as Emergency Exit Mode, while the rest of the screen still works.
 * @property isCoinControlEnabled whether the switch is on. While a change is saving, it shows the
 * new value.
 * @property isCoinControlUpdating whether the switch can't be changed right now, because a change
 * is saving.
 * @property showsCoinControlRows whether the "Your UTXOs" and "Labels" rows show. They wait for
 * coin control to be saved as on, so they don't show while turning it on is still saving.
 * @property coinCountText how many coins the wallet has, or `null` until they've loaded.
 * @property labelCountText how many labels the customer has, or `null` until they've loaded.
 * @property onShowLabels opens label management.
 */
data class UtxoManagementBodyModel(
  override val onBack: () -> Unit,
  val onStartConsolidation: () -> Unit,
  val isConsolidationAvailable: Boolean,
  val isCoinControlEnabled: Boolean,
  val isCoinControlUpdating: Boolean,
  val showsCoinControlRows: Boolean,
  val onCoinControlChange: (Boolean) -> Unit,
  val coinCountText: String?,
  val labelCountText: String?,
  val onShowCoins: () -> Unit,
  val onShowLabels: () -> Unit,
) : FormBodyModel(
    id = UtxoManagementEventTrackerScreenId.UTXO_MANAGEMENT,
    onBack = onBack,
    toolbar = ToolbarModel(leadingAccessory = BackAccessory(onClick = onBack)),
    header = FormHeaderModel(
      headline = "UTXO management",
      subline = "Manage or consolidate your UTXOs."
    ),
    mainContentList = listOfNotNull(
      FormMainContentModel.CustomContent(
        UtxoManagementSectionModel(
          key = "consolidation",
          icon = Icon.DotCoins,
          title = "Consolidation",
          body = "Choose which UTXOs to consolidate.",
          button = ButtonModel(
            text = "Start consolidation",
            isEnabled = isConsolidationAvailable,
            size = Compact,
            onClick = StandardClick(onStartConsolidation)
          )
        )
      ),
      FormMainContentModel.CustomContent(
        UtxoManagementSectionModel(
          key = "coin-control",
          icon = Icon.DotBitcoin,
          title = "Coin control",
          body = "When on, you can label your coins and choose which ones to spend.",
          switch = SwitchModel(
            checked = isCoinControlEnabled,
            onCheckedChange = onCoinControlChange,
            interactionsEnabled = !isCoinControlUpdating,
            testTag = "coin-control-toggle"
          )
        )
      ),
      DataList(
        items = listOf(
          DataList.Data(
            title = "Your UTXOs",
            sideText = coinCountText.orEmpty(),
            onClick = onShowCoins,
            showBottomDivider = true
          ),
          DataList.Data(
            title = "Labels",
            sideText = labelCountText.orEmpty(),
            onClick = onShowLabels,
            showBottomDivider = true
          )
        ).toImmutableList(),
        containerStyle = DataList.ContainerStyle.BORDERLESS
      ).takeIf { showsCoinControlRows }
    ).toImmutableList(),
    primaryButton = null
  )

/**
 * One section of [UtxoManagementBodyModel].
 *
 * @property switch the switch beside the title, or `null` for a section without one.
 * @property button the button under the description, or `null` for a section without one.
 */
data class UtxoManagementSectionModel(
  override val key: String,
  val icon: Icon,
  val title: String,
  val body: String,
  val switch: SwitchModel? = null,
  val button: ButtonModel? = null,
) : ComposeModel {
  @Composable
  override fun render(modifier: Modifier) {
    UtxoManagementSection(model = this, modifier = modifier)
  }
}

/**
 * Shown when the customer turns coin control off while coins are locked, following the coin
 * control Figma. Unlocking every coin turns coin control off; canceling leaves it on.
 *
 * @property lockedCount how many of the wallet's coins are locked.
 * @property isUnlocking whether the coins are being unlocked. Cancel and Back do nothing until
 * that's done. A swipe can still hide the sheet, since sheets can't block that yet; unlocking
 * keeps going, and a failure shows in a new sheet.
 */
data class DisableCoinControlSheetBodyModel(
  override val onBack: () -> Unit,
  val lockedCount: Int,
  val isUnlocking: Boolean,
  val onUnlockAllAndDisable: () -> Unit,
) : FormBodyModel(
    id = UtxoManagementEventTrackerScreenId.UTXO_MANAGEMENT_DISABLE_WITH_LOCKED_COINS,
    onBack = onBack,
    toolbar = null,
    header = FormHeaderModel(
      headline = "You cannot disable coin control with locked UTXOs",
      subline = "In order to turn off coin control, you'll need to unlock " +
        when (lockedCount) {
          1 -> "1 UTXO that is currently locked."
          else -> "$lockedCount UTXOs that are currently locked."
        } +
        " Labels will be preserved if coin control is turned back on."
    ),
    primaryButton = ButtonModel(
      text = "Unlock all and disable",
      treatment = PrimaryDestructive,
      isLoading = isUnlocking,
      size = Footer,
      onClick = StandardClick(onUnlockAllAndDisable)
    ),
    secondaryButton = ButtonModel(
      text = "Cancel",
      treatment = Secondary,
      isEnabled = !isUnlocking,
      size = Footer,
      onClick = StandardClick(onBack)
    ),
    renderContext = RenderContext.Sheet
  )
