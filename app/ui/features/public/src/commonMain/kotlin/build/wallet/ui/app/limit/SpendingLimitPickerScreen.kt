package build.wallet.ui.app.limit

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment.Companion.CenterHorizontally
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.limit.picker.SpendingLimitPickerModel
import build.wallet.ui.app.core.form.FormScreen
import build.wallet.ui.components.amount.AmountEntryTwoPaneScreen
import build.wallet.ui.components.amount.AnimatedHeroAmount
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.keypad.Keypad
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.toolbar.AmountEntryToolbar
import build.wallet.ui.components.toolbar.amountEntryBackgroundColor
import build.wallet.ui.tokens.LabelType

@Composable
fun SpendingLimitPickerScreen(
  modifier: Modifier = Modifier,
  model: SpendingLimitPickerModel,
) {
  val horizontalPadding = 20.dp
  BoxWithConstraints(modifier = modifier) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      SpendingLimitPickerTwoPaneScreen(model = model)
    } else {
      FormScreen(
        modifier = Modifier.fillMaxSize(),
        onBack = model.onBack,
        background = amountEntryBackgroundColor(),
        horizontalPadding = 0,
        toolbarContent = {
          AmountEntryToolbar(
            modifier = Modifier.padding(horizontal = horizontalPadding),
            model = model.toolbarModel
          )
        },
        mainContent = {
          Spacer(Modifier.weight(1F))

          AnimatedHeroAmount(
            modifier =
              Modifier.align(CenterHorizontally)
                .padding(horizontal = 20.dp)
                .clipToBounds(),
            primaryAmount = model.amountModel.primaryAmount,
            primaryAmountGhostedSubstringRange = model.amountModel.primaryAmountGhostedSubstringRange,
            primaryAmountLabelType = LabelType.Display1,
            contextLine = model.amountModel.secondaryAmount,
            centerContent = true
          )

          Spacer(Modifier.height(16.dp))

          Spacer(Modifier.weight(1F))

          Keypad(
            modifier =
              Modifier.padding(horizontal = horizontalPadding),
            showDecimal = model.keypadModel.showDecimal,
            onButtonPress = model.keypadModel.onButtonPress
          )
        },
        footerContent = {
          Button(
            modifier = Modifier.padding(horizontal = horizontalPadding),
            model = model.setLimitButtonModel
          )
        }
      )
    }
  }
}

/**
 * Expanded-window layout for [SpendingLimitPickerScreen]: the limit amount on the left, and the
 * keypad with the Set limit button on the right.
 */
@Composable
private fun SpendingLimitPickerTwoPaneScreen(model: SpendingLimitPickerModel) {
  AmountEntryTwoPaneScreen(
    modifier = Modifier.fillMaxSize(),
    onBack = model.onBack,
    toolbarModel = model.toolbarModel,
    amountContent = {
      AnimatedHeroAmount(
        modifier =
          Modifier.align(CenterHorizontally)
            .clipToBounds(),
        primaryAmount = model.amountModel.primaryAmount,
        primaryAmountGhostedSubstringRange = model.amountModel.primaryAmountGhostedSubstringRange,
        primaryAmountLabelType = LabelType.Display1,
        contextLine = model.amountModel.secondaryAmount,
        centerContent = true
      )
    },
    keypadContent = {
      Keypad(
        showDecimal = model.keypadModel.showDecimal,
        onButtonPress = model.keypadModel.onButtonPress
      )
    },
    footerContent = {
      Button(model = model.setLimitButtonModel)
    }
  )
}
