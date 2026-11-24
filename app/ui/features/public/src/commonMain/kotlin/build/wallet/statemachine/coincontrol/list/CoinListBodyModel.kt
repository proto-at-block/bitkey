package build.wallet.statemachine.coincontrol.list

import androidx.compose.ui.text.AnnotatedString
import build.wallet.statemachine.coincontrol.CoinRowModel
import build.wallet.statemachine.coincontrol.toListItemModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListGroupStyle
import build.wallet.ui.model.tab.CircularTabRowModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.tokens.LabelType
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * The Settings coin list, following the coin control Figma's "Coin control" screen (Available and
 * Locked tabs) with design system parts:
 *
 * - Header: "Coin control".
 * - The Available / Locked tabs, as a tab row.
 * - How many coins the tab has, such as "44 coins", in mono capitals.
 * - The tab's coins, as coin rows with the bitcoin avatar. Locked coins carry the "LOCKED" tag.
 *
 * Figma's search, sort and filter controls aren't built. Figma doesn't draw empty tabs, so an
 * empty tab shows a line of placeholder text.
 *
 * @property coins the selected tab's coins, newest first.
 */
data class CoinListBodyModel(
  override val onBack: () -> Unit,
  val selectedTab: CoinListTab,
  val onSelectTab: (CoinListTab) -> Unit,
  val coins: ImmutableList<CoinRowModel>,
) : FormBodyModel(
    id = CoinListEventTrackerScreenId.COIN_LIST,
    onBack = onBack,
    toolbar = ToolbarModel(leadingAccessory = BackAccessory(onClick = onBack)),
    header = FormHeaderModel(headline = "Coin control"),
    mainContentList = buildList {
      add(
        FormMainContentModel.CircularTabRow(
          item = CircularTabRowModel(
            items = CoinListTab.entries.map { it.title }.toImmutableList(),
            selectedItemIndex = selectedTab.ordinal,
            onClick = { index -> onSelectTab(CoinListTab.entries[index]) },
            key = "coin-list-tabs"
          )
        )
      )
      when {
        coins.isEmpty() -> add(
          FormMainContentModel.AnnotatedText(
            text = AnnotatedString(selectedTab.emptyText),
            type = LabelType.Body3Regular,
            treatment = LabelTreatment.Secondary
          )
        )
        else -> {
          add(
            FormMainContentModel.AnnotatedText(
              text = AnnotatedString(
                when (coins.size) {
                  1 -> "1 coin"
                  else -> "${coins.size} coins"
                }
              ),
              type = LabelType.Body2MonoCaps
            )
          )
          add(
            FormMainContentModel.ListGroup(
              listGroupModel = ListGroupModel(
                items = coins.map { it.toListItemModel() }.toImmutableList(),
                style = ListGroupStyle.NONE
              )
            )
          )
        }
      }
    }.toImmutableList(),
    primaryButton = null
  )

private val CoinListTab.title: String
  get() = when (this) {
    CoinListTab.Available -> "Available"
    CoinListTab.Locked -> "Locked"
  }

/** Placeholder copy: Figma doesn't have empty tabs yet. */
private val CoinListTab.emptyText: String
  get() = when (this) {
    CoinListTab.Available -> "You don't have any available coins."
    CoinListTab.Locked -> "You don't have any locked coins."
  }
