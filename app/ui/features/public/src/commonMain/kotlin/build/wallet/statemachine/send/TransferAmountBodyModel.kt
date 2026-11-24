package build.wallet.statemachine.send

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import build.wallet.analytics.events.screen.EventTrackerScreenInfo
import build.wallet.statemachine.core.BodyModel
import build.wallet.statemachine.keypad.KeypadModel
import build.wallet.statemachine.money.amount.MoneyAmountEntryModel
import build.wallet.statemachine.send.amountentry.SmartBarModel
import build.wallet.ui.app.send.TransferAmountScreen
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.label.LabelTreatment.Secondary
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Size.Footer
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarTitleModel
import build.wallet.ui.model.toolbar.ToolbarModel
import dev.zacsweers.redacted.annotations.Redacted

data class TransferAmountBodyModel(
  override val onBack: () -> Unit,
  @Redacted
  val toolbar: ToolbarModel, // Balance is exposed in this model so redacting it
  val amountModel: MoneyAmountEntryModel,
  val keypadModel: KeypadModel,
  val primaryButton: ButtonModel,
  val smartBarModel: SmartBarModel?,
  val amountDisabled: Boolean,
  val amountContextLineTreatment: LabelTreatment = Secondary,
  val shouldTriggerContextualErrorFeedback: Boolean = false,
  val useSmartBar: Boolean = true,
  val onSwapCurrencyClick: (() -> Unit)? = null,
  /** When set, the amount's context line shows an info icon and tapping it calls this. */
  val onAmountContextLineInfoClick: (() -> Unit)? = null,
  // We don't want to track this for privacy reasons
  override val eventTrackerScreenInfo: EventTrackerScreenInfo? = null,
) : BodyModel() {
  constructor(
    onBack: () -> Unit,
    balanceTitle: String,
    amountModel: MoneyAmountEntryModel,
    keypadModel: KeypadModel,
    smartBarModel: SmartBarModel?,
    continueButtonEnabled: Boolean,
    amountDisabled: Boolean,
    amountContextLineTreatment: LabelTreatment = Secondary,
    shouldTriggerContextualErrorFeedback: Boolean = false,
    useSmartBar: Boolean = true,
    onContinueClick: () -> Unit,
    onSwapCurrencyClick: (() -> Unit)? = null,
    onAmountContextLineInfoClick: (() -> Unit)? = null,
  ) : this(
    onBack = onBack,
    toolbar =
      ToolbarModel(
        leadingAccessory = BackAccessory(onClick = onBack),
        title =
          ToolbarTitleModel.Inline(
            title = "Amount",
            subtitle = balanceTitle
          )
      ),
    amountModel = amountModel,
    keypadModel = keypadModel,
    primaryButton =
      ButtonModel(
        text = "Continue",
        isEnabled = continueButtonEnabled,
        size = Footer,
        onClick = StandardClick(onContinueClick)
      ),
    smartBarModel = smartBarModel,
    amountDisabled = amountDisabled,
    amountContextLineTreatment = amountContextLineTreatment,
    shouldTriggerContextualErrorFeedback = shouldTriggerContextualErrorFeedback,
    useSmartBar = useSmartBar,
    onSwapCurrencyClick = onSwapCurrencyClick,
    onAmountContextLineInfoClick = onAmountContextLineInfoClick
  )

  @Composable
  override fun render(modifier: Modifier) {
    TransferAmountScreen(modifier, model = this)
  }
}
