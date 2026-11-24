package build.wallet.statemachine.coincontrol.detail

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import build.wallet.compose.collections.emptyImmutableList
import kotlinx.collections.immutable.persistentListOf
import build.wallet.ui.app.coincontrol.CoinDetailScreen
import build.wallet.ui.app.coincontrol.CoinLockSliderModel
import androidx.compose.ui.text.AnnotatedString
import build.wallet.feature.flags.CoinSlideToLock
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormHeaderModel.SublineTreatment.MONO
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.form.FormMainContentModel.DataList
import build.wallet.statemachine.core.form.RenderContext
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Size.ToolbarAccessory
import build.wallet.ui.model.button.ButtonModel.Size.Footer
import build.wallet.ui.model.button.ButtonModel.Treatment.Secondary
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.icon.IconTint
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListGroupStyle
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.list.ListItemModel
import build.wallet.ui.model.list.ListItemTreatment
import build.wallet.ui.model.switch.SwitchModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.tokens.LabelType
import dev.zacsweers.redacted.annotations.Redacted
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * One coin's details, following the coin control Figma's "Coin detail view" with design system
 * parts:
 *
 * - Header: a bitcoin avatar, what the coin is ([titleText]), and the full address in alternating
 *   groups of four.
 * - Under the header: the coin's status, such as "Locked • Oct 27 at 6:02 pm • 6 confirmations".
 * - Rows: the amount, the transaction that created the coin, the labels with "Manage", which
 *   opens the label sheet, and the lock switch.
 * - A Done button that leaves the screen.
 *
 * With [slideToLock] on, a slide to lock at the bottom takes the place of the lock switch and Done
 * button, and can build a fullscreen dots padlock as it slides. This is an experiment.
 *
 * Figma shows the labels as tags under the labels row. Rows have no tags, so they're the row's
 * second line, in capitals, the same as coin rows. The activity history isn't built yet.
 *
 * @property titleText what the coin is: "Received", "Change" or "Consolidated".
 * @property address the full address the coin was received at, or `null` when it can't be
 * decoded.
 * @property outputText the coin's transaction and output, such as "c4f5...67be:0", shown in place
 * of the address when there isn't one.
 * @property receivedText when the coin confirmed, such as "Oct 28 at 10:11 am", "Confirmed" when that time isn't known, or "Pending".
 * @property confirmationsText how many confirmations the coin has, such as "6 confirmations", or
 * `null` while it's pending or that isn't known yet.
 * @property amountText the coin's amount in the customer's fiat currency, or in bitcoin when
 * there's no exchange rate.
 * @property secondaryAmountText the coin's amount in bitcoin, or `null` when [amountText] is
 * already in bitcoin.
 * @property createdByText the shortened ID of the transaction that created the coin.
 * @property labelNames the coin's label names, in the order the customer created them.
 * @property isLocked whether the coin is locked. While a change is saving, it shows the new value.
 * @property isLockUpdating whether a lock change is saving. The lock can't be changed until it's
 * done.
 * @property isConfirmingUnlock whether the unlock sheet is asking the customer to confirm, so the
 * slider waits at the unlocked end.
 * @property isLeaving whether the customer chose to leave while a change is saving. The screen
 * closes once it's saved, and Done shows that it's waiting.
 * @property slideToLock whether a slide to lock replaces the lock switch and Done, and whether it
 * builds the padlock.
 * @property onLockedChange called with the new value when the customer flips the switch or slides
 * to the end.
 * @property onEditLabels opens the label sheet.
 */
data class CoinDetailBodyModel(
  override val onBack: () -> Unit,
  val titleText: String,
  @Redacted val address: String?,
  val outputText: String,
  val receivedText: String,
  val confirmationsText: String?,
  val amountText: String,
  val secondaryAmountText: String?,
  val createdByText: String,
  val labelNames: ImmutableList<String>,
  val isLocked: Boolean,
  val isLockUpdating: Boolean,
  val isConfirmingUnlock: Boolean,
  val isLeaving: Boolean,
  val slideToLock: CoinSlideToLock,
  val onLockedChange: (Boolean) -> Unit,
  val onEditLabels: () -> Unit,
) : FormBodyModel(
    id = CoinDetailEventTrackerScreenId.COIN_DETAIL,
    onBack = onBack,
    toolbar = ToolbarModel(leadingAccessory = BackAccessory(onClick = onBack)),
    header = FormHeaderModel(
      iconModel = IconModel(icon = Icon.Bitcoin, iconSize = IconSize.Avatar),
      headline = titleText,
      sublineModel = address?.let(LabelModel::chunkedAddress) ?: LabelModel.StringModel(outputText),
      sublineTreatment = MONO
    ),
    mainContentList = listOfNotNull(
      FormMainContentModel.AnnotatedText(
        text = AnnotatedString(
          listOfNotNull(
            "Locked".takeIf { isLocked },
            receivedText,
            confirmationsText
          ).joinToString(" • ")
        ),
        type = LabelType.Body4Regular,
        treatment = LabelTreatment.Secondary
      ),
      DataList(
        items = listOf(
          DataList.Data(
            title = "Amount",
            sideText = amountText,
            secondarySideText = secondaryAmountText,
            showBottomDivider = true
          ),
          DataList.Data(
            title = "Created by",
            sideText = createdByText,
            showBottomDivider = true
          ),
          DataList.Data(
            title = "Labels",
            secondaryTitle = labelNames.takeIf { it.isNotEmpty() }
              ?.joinToString(" · ") { it.uppercase() },
            sideText = "Manage",
            onClick = onEditLabels,
            showBottomDivider = true
          )
        ).toImmutableList(),
        containerStyle = DataList.ContainerStyle.BORDERLESS
      ),
      FormMainContentModel.ListGroup(
        listGroupModel = ListGroupModel(
          items = listOf(
            ListItemModel(
              title = "Lock this UTXO",
              treatment = ListItemTreatment.SECONDARY,
              // The row toggles too, which is how screen readers flip the switch: a row without
              // a tap is announced as disabled, and its switch only handles touches.
              onClick = { onLockedChange(!isLocked) }.takeIf { !isLockUpdating },
              trailingAccessory = ListItemAccessory.SwitchAccessory(
                model = SwitchModel(
                  checked = isLocked,
                  onCheckedChange = onLockedChange,
                  interactionsEnabled = !isLockUpdating,
                  testTag = "coin-lock-toggle"
                )
              )
            )
          ).toImmutableList(),
          style = ListGroupStyle.NONE
        )
      ).takeIf { slideToLock == CoinSlideToLock.Off }
    ).toImmutableList(),
    primaryButton = ButtonModel(
      text = "Done",
      isLoading = isLeaving,
      size = Footer,
      onClick = StandardClick(onBack)
    ).takeIf { slideToLock == CoinSlideToLock.Off },
    preFooterContentList = if (slideToLock != CoinSlideToLock.Off) {
      persistentListOf(
        FormMainContentModel.CustomContent(
          CoinLockSliderModel(
            isLocked = isLocked,
            isConfirmingUnlock = isConfirmingUnlock,
            isEnabled = !isLockUpdating && !isLeaving,
            showsPadlock = slideToLock == CoinSlideToLock.SliderAndPadlock,
            onLockedChange = onLockedChange
          )
        )
      )
    } else {
      emptyImmutableList()
    }
  ) {
  @Composable
  override fun render(modifier: Modifier) {
    CoinDetailScreen(model = this, modifier = modifier)
  }
}

/**
 * Confirms unlocking a coin, following the coin control Figma's "Unlocking" flow.
 */
data class CoinUnlockSheetBodyModel(
  override val onBack: () -> Unit,
  val onUnlock: () -> Unit,
) : FormBodyModel(
    id = CoinDetailEventTrackerScreenId.COIN_DETAIL_UNLOCK,
    onBack = onBack,
    toolbar = null,
    header = FormHeaderModel(
      headline = "Unlock UTXO",
      subline = "Are you sure you want to unlock this UTXO? It will remain unlocked and may be " +
        "automatically included in spends or consolidations."
    ),
    primaryButton = ButtonModel(
      text = "Unlock",
      size = Footer,
      onClick = StandardClick(onUnlock)
    ),
    secondaryButton = ButtonModel(
      text = "Cancel",
      treatment = Secondary,
      size = Footer,
      onClick = StandardClick(onBack)
    ),
    renderContext = RenderContext.Sheet
  )

/**
 * The sheet where the customer chooses which of their labels a coin has, following the coin
 * control Figma's "Manage labels" flow. It only assigns labels that already exist; labels are
 * created, renamed and deleted in label management, which [onManageLabels] opens.
 *
 * With no labels, it follows Figma's empty sheet: the coin, "0 labels", and a prompt to add one.
 *
 * @property coinTitleText what the coin is, such as "Change", shown in the empty sheet.
 * @property coinAmountText the coin's amount, shown in the empty sheet.
 * @property coinSecondaryAmountText the coin's amount in bitcoin, or `null` when
 * [coinAmountText] is already in bitcoin.
 * @property labels every label, in the order the customer created them.
 * @property isSaving whether the choice is saving.
 * @property onDone saves the labels that are checked.
 * @property onManageLabels opens label management, or `null` when this entry point can't open it
 * yet. Figma's "Edit" and "Add new" buttons only show when it's set.
 */
data class CoinLabelsSheetBodyModel(
  override val onBack: () -> Unit,
  val coinTitleText: String,
  val coinAmountText: String,
  val coinSecondaryAmountText: String?,
  val labels: ImmutableList<CoinLabelOptionModel>,
  val isSaving: Boolean,
  val onDone: () -> Unit,
  val onManageLabels: (() -> Unit)?,
) : FormBodyModel(
    id = CoinDetailEventTrackerScreenId.COIN_DETAIL_LABELS,
    onBack = onBack,
    toolbar = onManageLabels?.let {
      ToolbarModel(
        trailingAccessory = ToolbarAccessoryModel.ButtonAccessory(
          model = ButtonModel(
            text = if (labels.isEmpty()) "Add new" else "Edit",
            treatment = Secondary,
            size = ToolbarAccessory,
            onClick = StandardClick(it)
          )
        )
      )
    },
    header = FormHeaderModel(
      headline = if (labels.isEmpty()) "Label your UTXO" else "Manage labels",
      subline = null
    ),
    mainContentList = when {
      labels.isEmpty() -> listOf(
        FormMainContentModel.ListGroup(
          listGroupModel = ListGroupModel(
            items = listOf(
              ListItemModel(
                title = coinTitleText,
                leadingAccessory = ListItemAccessory.IconAccessory(
                  model = IconModel(icon = Icon.Bitcoin, iconSize = IconSize.Small)
                ),
                sideText = coinAmountText,
                secondarySideText = coinSecondaryAmountText
              )
            ).toImmutableList(),
            style = ListGroupStyle.DIVIDER
          )
        ),
        FormMainContentModel.Showcase(
          content = FormMainContentModel.Showcase.Content.IconContent(
            icon = Icon.DotIconsSearch,
            widthDp = 69,
            heightDp = 69
          ),
          title = "No labels found",
          body = LabelModel.StringModel("Add your first label to get started."),
          fillAvailableSpace = false
        )
      )
      else -> listOf(
        FormMainContentModel.ListGroup(
          listGroupModel = ListGroupModel(
            header = labelCountText(labels.size),
            items = labels.map { it.toListItemModel(isEnabled = !isSaving) }.toImmutableList(),
            style = ListGroupStyle.DIVIDER
          )
        )
      )
    }.toImmutableList(),
    primaryButton = when {
      labels.isEmpty() && onManageLabels != null -> ButtonModel(
        text = "Add new label",
        size = Footer,
        onClick = StandardClick(onManageLabels)
      )
      labels.isEmpty() -> ButtonModel(
        text = "Done",
        size = Footer,
        onClick = StandardClick(onBack)
      )
      else -> ButtonModel(
        text = "Done",
        isLoading = isSaving,
        size = Footer,
        onClick = StandardClick(onDone)
      )
    },
    renderContext = RenderContext.Sheet
  )

/**
 * @property id stable key for the label, unique within the sheet.
 */
data class CoinLabelOptionModel(
  val id: String,
  val name: String,
  val isSelected: Boolean,
  val onToggle: () -> Unit,
)

private fun labelCountText(count: Int) = if (count == 1) "1 label" else "$count labels"

/**
 * Follows Figma: the name in capitals, with a check at the end when it's chosen. The row handles
 * taps, and it's announced as a checkbox with its state.
 */
private fun CoinLabelOptionModel.toListItemModel(isEnabled: Boolean) =
  ListItemModel(
    title = name.uppercase(),
    titleType = LabelType.Body2Mono,
    trailingAccessory = ListItemAccessory.IconAccessory(
      model = IconModel(
        icon = Icon.Checkmark,
        iconSize = IconSize.Small,
        iconTint = IconTint.On60
      )
    ).takeIf { isSelected },
    selected = isSelected,
    checked = isSelected,
    onClick = onToggle.takeIf { isEnabled }
  )
