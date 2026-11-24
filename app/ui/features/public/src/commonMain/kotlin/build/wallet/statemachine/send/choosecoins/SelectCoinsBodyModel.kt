package build.wallet.statemachine.send.choosecoins

import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Size.Footer
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListGroupStyle
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.list.ListItemModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import kotlinx.collections.immutable.immutableListOf

/**
 * The send flow's coin control step. Labeling the change isn't built yet, so "Your change" is
 * display-only.
 *
 * @property coinsInText the total of the coins the send spends, in fiat when there are exchange
 * rates, or `null` when it couldn't be worked out.
 * @property coinsInSecondaryText the same total in bitcoin when [coinsInText] is in fiat.
 * @property changeText the change the send creates, in fiat when there are exchange rates, or
 * `null` when it couldn't be worked out.
 * @property changeSecondaryText the same change in bitcoin when [changeText] is in fiat.
 */
data class SelectCoinsBodyModel(
  override val onBack: () -> Unit,
  val coinsInText: String?,
  val coinsInSecondaryText: String?,
  val changeText: String?,
  val changeSecondaryText: String?,
  val onCoinsIn: () -> Unit,
  val onContinue: () -> Unit,
) : FormBodyModel(
    id = ChooseCoinsEventTrackerScreenId.SEND_SELECT_COINS,
    onBack = onBack,
    toolbar = ToolbarModel(leadingAccessory = BackAccessory(onClick = onBack)),
    header = FormHeaderModel(
      headline = "Select and label your coins",
      sublineModel = LabelModel.StringModel(
        "Manually select or auto-select the coins used in your transaction. " +
          "Manage labels for the change created from the transaction."
      )
    ),
    mainContentList = immutableListOf(
      FormMainContentModel.ListGroup(
        listGroupModel = ListGroupModel(
          header = "Coin control",
          items = immutableListOf(
            ListItemModel(
              title = "Coins in",
              sideText = coinsInText,
              secondarySideText = coinsInSecondaryText,
              trailingAccessory = ListItemAccessory.drillIcon(),
              onClick = onCoinsIn
            ),
            ListItemModel(
              title = "Your change",
              sideText = changeText,
              secondarySideText = changeSecondaryText
            )
          ),
          style = ListGroupStyle.CARD_GROUP_DIVIDER
        )
      )
    ),
    primaryButton = ButtonModel(
      text = "Continue",
      size = Footer,
      onClick = StandardClick(onContinue)
    )
  )
