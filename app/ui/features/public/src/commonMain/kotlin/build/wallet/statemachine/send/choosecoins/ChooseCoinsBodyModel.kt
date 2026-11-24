package build.wallet.statemachine.send.choosecoins

import build.wallet.statemachine.coincontrol.CoinRowModel
import build.wallet.statemachine.coincontrol.toListItemModel
import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Size.Footer
import build.wallet.ui.model.callout.CalloutModel
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListGroupStyle
import build.wallet.ui.model.list.ListItemModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * Follows the coin control prototype's picker screen using design system components. The
 * prototype's sticky progress bar is a summary card here. The state machine only produces the
 * display values below, so adopting the final designs only changes this file and
 * [CoinRowModel.toListItemModel].
 *
 * @property coins every unspent coin in the wallet, including frozen ones that can't be chosen.
 */
data class ChooseCoinsBodyModel(
  override val onBack: () -> Unit,
  val coins: ImmutableList<CoinRowModel>,
  val summary: ChooseCoinsSummaryModel,
  val canFinish: Boolean,
  val onDone: () -> Unit,
  val onUseAutomatic: () -> Unit,
) : FormBodyModel(
    id = ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS,
    onBack = onBack,
    toolbar = ToolbarModel(leadingAccessory = BackAccessory(onClick = onBack)),
    header = FormHeaderModel(
      headline = "Choose coins",
      sublineModel = LabelModel.StringModel(
        "These are the amounts of bitcoin you've received and haven't spent. " +
          "Select at least the amount plus the network fee."
      )
    ),
    mainContentList = buildList {
      add(
        FormMainContentModel.ListGroup(
          listGroupModel = ListGroupModel(
            items = summary.toListItems(),
            style = ListGroupStyle.CARD_GROUP_DIVIDER
          )
        )
      )
      summary.warningText?.let { warning ->
        add(
          FormMainContentModel.Callout(
            item = CalloutModel(title = warning, treatment = CalloutModel.Treatment.Warning)
          )
        )
      }
      add(
        FormMainContentModel.ListGroup(
          listGroupModel = ListGroupModel(
            items = when {
              coins.isEmpty() -> listOf(ListItemModel(title = "No coins to choose from"))
              else -> coins.map { it.toListItemModel() }
            }.toImmutableList(),
            style = ListGroupStyle.NONE
          )
        )
      )
    }.toImmutableList(),
    primaryButton = ButtonModel(
      text = "Done",
      isEnabled = canFinish,
      size = Footer,
      onClick = StandardClick(onDone)
    ),
    secondaryButton = ButtonModel(
      text = "Auto select",
      treatment = ButtonModel.Treatment.Secondary,
      size = Footer,
      onClick = StandardClick(onUseAutomatic)
    )
  )

/**
 * @property selectedText the selected amount, followed by how much is needed when that's known,
 * such as "₿40,000 of ₿36,000".
 * @property selectedCountText how many coins are selected, such as "2 coins".
 * @property feeText the estimated network fee for the selected coins, or `null` when there's no
 * fee rate. Before anything is selected, it's the fee for one coin.
 * @property balanceText how far the selection is from what's needed: the amount still needed
 * while it falls short, the estimated change once it's covered, or `null` when there's nothing
 * to show.
 * @property warningText why the customer can't finish for a reason the summary doesn't show, or
 * `null` when there isn't one.
 */
data class ChooseCoinsSummaryModel(
  val selectedText: String,
  val selectedCountText: String,
  val feeText: String?,
  val balanceText: String?,
  val warningText: String?,
)

private fun ChooseCoinsSummaryModel.toListItems(): ImmutableList<ListItemModel> =
  buildList {
    add(
      ListItemModel(
        title = "Selected",
        secondaryText = selectedCountText,
        sideText = selectedText,
        secondarySideText = balanceText
      )
    )
    feeText?.let {
      add(ListItemModel(title = "Network fee", sideText = it))
    }
  }.toImmutableList()
