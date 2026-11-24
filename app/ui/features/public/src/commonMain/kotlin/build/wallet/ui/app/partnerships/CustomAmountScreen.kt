package build.wallet.ui.app.partnerships

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment.Companion.CenterHorizontally
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import build.wallet.amount.KeypadButton
import build.wallet.platform.haptics.HapticsEffect
import build.wallet.statemachine.keypad.KeypadModel
import build.wallet.statemachine.partnerships.purchase.CustomAmountBodyModel
import build.wallet.ui.app.core.form.FormScreen
import build.wallet.ui.components.amount.AmountEntryKeypadFeedback
import build.wallet.ui.components.amount.AmountEntryTwoPaneScreen
import build.wallet.ui.components.amount.AnimatedHeroAmount
import build.wallet.ui.components.amount.amountEntryKeypadFeedback
import build.wallet.ui.components.amount.rememberAmountEntryShakeOffset
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.keypad.Keypad
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.toolbar.AmountEntryToolbar
import build.wallet.ui.components.toolbar.amountEntryBackgroundColor
import build.wallet.ui.tokens.LabelType

@Composable
fun CustomAmountScreen(
  modifier: Modifier = Modifier,
  model: CustomAmountBodyModel,
) {
  val horizontalPadding = 20.dp
  var lastKeypadFeedback by remember { mutableStateOf<AmountEntryKeypadFeedback?>(null) }
  var keypadPressCount by remember { mutableIntStateOf(0) }
  val feedbackForKeypadButton = { keypadButton: KeypadButton ->
    amountEntryKeypadFeedback(
      keypadButton = keypadButton,
      isButtonPressRejected = model.keypadModel.isButtonPressRejected(keypadButton),
      shouldTriggerContextualErrorFeedback = model.isAmountAboveMaximum
    )
  }
  val amountShakeOffsetPx =
    rememberAmountEntryShakeOffset(
      trigger =
        if (lastKeypadFeedback?.shouldShake == true) {
          keypadPressCount
        } else {
          null
        },
      hapticsEffect = HapticsEffect.Reject
    )
  BoxWithConstraints(modifier = modifier) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      CustomAmountTwoPaneScreen(
        model = model,
        amountShakeOffsetPx = amountShakeOffsetPx,
        hapticsEffectForButtonPress = { keypadButton ->
          feedbackForKeypadButton(keypadButton).hapticsEffect
        },
        onKeypadButtonPressed = {
          lastKeypadFeedback = feedbackForKeypadButton(it)
          keypadPressCount += 1
        }
      )
    } else {
      FormScreen(
        modifier = Modifier.fillMaxSize(),
        onBack = model.onBack,
        background = amountEntryBackgroundColor(),
        horizontalPadding = 0,
        toolbarContent = {
          AmountEntryToolbar(
            modifier = Modifier.padding(horizontal = horizontalPadding),
            model = model.toolbar
          )
        },
        mainContent = {
          Column(
            modifier = Modifier.weight(1F)
          ) {
            Spacer(Modifier.weight(1F))
            AnimatedHeroAmount(
              modifier =
                Modifier.align(CenterHorizontally)
                  .graphicsLayer { translationX = amountShakeOffsetPx }
                  .padding(horizontal = 20.dp)
                  .clipToBounds(),
              primaryAmount = model.amountModel.primaryAmount,
              primaryAmountGhostedSubstringRange = model.amountModel.primaryAmountGhostedSubstringRange,
              primaryAmountLabelType = LabelType.Display1,
              contextLine = model.amountModel.secondaryAmount,
              contextLineTreatment = model.amountContextLineTreatment,
              centerContent = true,
              onSwapClick = null,
              disabled = false
            )
            Spacer(Modifier.weight(1F))

            Keypad(
              modifier =
                Modifier.padding(horizontal = horizontalPadding),
              showDecimal = model.keypadModel.showDecimal,
              hapticsEffectForButtonPress = { keypadButton ->
                feedbackForKeypadButton(keypadButton).hapticsEffect
              },
              onButtonPress = rememberTrackingKeypadPresses(model.keypadModel, onKeypadButtonPressed = {
                lastKeypadFeedback = feedbackForKeypadButton(it)
                keypadPressCount += 1
              })
            )
          }
        },
        footerContent = {
          Button(
            modifier = Modifier.padding(horizontal = horizontalPadding),
            model = model.primaryButton
          )
        }
      )
    }
  }
}

/**
 * Expanded-window layout for [CustomAmountScreen]: the hero amount on the left, and the keypad
 * with the Continue button on the right. Keypad feedback state is owned by [CustomAmountScreen] so
 * it survives folding and unfolding.
 */
@Composable
private fun CustomAmountTwoPaneScreen(
  model: CustomAmountBodyModel,
  amountShakeOffsetPx: Float,
  hapticsEffectForButtonPress: (KeypadButton) -> HapticsEffect?,
  onKeypadButtonPressed: (KeypadButton) -> Unit,
) {
  AmountEntryTwoPaneScreen(
    modifier = Modifier.fillMaxSize(),
    onBack = model.onBack,
    toolbarModel = model.toolbar,
    amountContent = {
      AnimatedHeroAmount(
        modifier =
          Modifier.align(CenterHorizontally)
            .graphicsLayer { translationX = amountShakeOffsetPx }
            .clipToBounds(),
        primaryAmount = model.amountModel.primaryAmount,
        primaryAmountGhostedSubstringRange = model.amountModel.primaryAmountGhostedSubstringRange,
        primaryAmountLabelType = LabelType.Display1,
        contextLine = model.amountModel.secondaryAmount,
        contextLineTreatment = model.amountContextLineTreatment,
        centerContent = true,
        onSwapClick = null,
        disabled = false
      )
    },
    keypadContent = {
      Keypad(
        showDecimal = model.keypadModel.showDecimal,
        hapticsEffectForButtonPress = hapticsEffectForButtonPress,
        onButtonPress = rememberTrackingKeypadPresses(model.keypadModel, onKeypadButtonPressed)
      )
    },
    footerContent = {
      Button(model = model.primaryButton)
    }
  )
}

@Composable
private fun rememberTrackingKeypadPresses(
  keypadModel: KeypadModel,
  onKeypadButtonPressed: (KeypadButton) -> Unit,
): (KeypadButton) -> Unit {
  return remember(keypadModel, onKeypadButtonPressed) {
    { keypadButton ->
      onKeypadButtonPressed(keypadButton)
      keypadModel.onButtonPress(keypadButton)
    }
  }
}
