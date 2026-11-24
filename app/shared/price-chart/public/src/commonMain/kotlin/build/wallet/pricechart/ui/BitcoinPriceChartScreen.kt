package build.wallet.pricechart.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import bitkey.ui.framework_public.generated.resources.Res
import bitkey.ui.framework_public.generated.resources.small_icon_arrow_up
import build.wallet.money.currency.BTC
import build.wallet.pricechart.BitcoinPriceDetailsBodyModel
import build.wallet.pricechart.PriceDirection
import build.wallet.pricechart.SelectedPointData
import build.wallet.statemachine.core.Icon.BitcoinStroked
import build.wallet.statemachine.core.LabelModel
import build.wallet.ui.components.icon.IconImage
import build.wallet.ui.components.label.*
import build.wallet.ui.components.layout.MeasureWithoutPlacement
import build.wallet.ui.compose.thenIf
import build.wallet.ui.model.icon.IconImage
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import org.jetbrains.compose.resources.vectorResource

@Composable
internal fun BitcoinPriceChartScreen(model: BitcoinPriceDetailsBodyModel) {
  BitcoinPriceSummary(model = model)
  BitcoinPriceChart(model = model)
}

/**
 * The bitcoin price for the selected (or latest) point. Shown above the chart on compact windows
 * and beside it on expanded windows, where [heroLockup] stacks the Bitcoin icon on top of the price
 * and sets the text at hero sizes to fill the pane.
 */
@Composable
internal fun BitcoinPriceSummary(
  model: BitcoinPriceDetailsBodyModel,
  heroLockup: Boolean = false,
) {
  SelectedPointDetails(
    isLoading = model.isLoading,
    fiatCurrencyCode = model.fiatCurrencyCode,
    data = model.selectedPointData as? SelectedPointData.BtcPrice,
    heroLockup = heroLockup
  )
}

/**
 * The bitcoin price chart with the selected point's timestamp, or its loading and error states.
 * Fills the space it's given.
 */
@Composable
internal fun BitcoinPriceChart(model: BitcoinPriceDetailsBodyModel) {
  val showChart = model.data.isNotEmpty() && (!model.isLoading || model.preservePreviousChartWhileLoading)
  val alpha by animateFloatAsState(
    targetValue = if (showChart) 1f else 0f
  )
  if (model.failedToLoad) {
    LoadingErrorMessage()
  } else if (!showChart) {
    Spacer(modifier = Modifier.fillMaxSize())
  } else {
    Column(
      modifier = Modifier
        .fillMaxSize()
    ) {
      SelectedPointTimeDisplay(
        selectedPointTimeText = model.selectedPointTimestamp
      )
      Spacer(modifier = Modifier.size(6.dp))
      PriceChart(
        dataPoints = model.data,
        range = model.range,
        initialSelectedPoint = model.selectedPoint,
        onPointSelected = model.onPointSelected,
        onDisplayedPointSelected = model.onDisplayedPointSelected,
        colorPrimary = WalletTheme.colors.foreground,
        formatYLabel = model.formatFiatValue,
        isInteractive = !model.isLoading,
        lineCornerRadius = 12.dp,
        modifier = Modifier
          .fillMaxSize()
          .alpha(alpha)
      )
    }
  }
}

/**
 * Displays the [selectedPointTimeText] when it's not empty and
 * gracefully animates it away when the value is cleared.
 */
@Composable
internal fun SelectedPointTimeDisplay(selectedPointTimeText: String?) {
  val selectedTimestampAlpha by animateFloatAsState(
    targetValue = if (selectedPointTimeText == null) 0f else 1f
  )
  val notBlankSelectedPointTimeText by produceState("", selectedPointTimeText) {
    // don't clear selectedPointTimeText to preserve animation
    selectedPointTimeText?.let { value = it }
  }

  Label(
    model = LabelModel.StringModel(notBlankSelectedPointTimeText),
    treatment = LabelTreatment.Secondary,
    type = LabelType.Body3Medium,
    modifier = Modifier.alpha(selectedTimestampAlpha)
  )
}

/**
 * Displays the currently selected chart point or the latest point
 * if nothing is selected.
 */
@Composable
private fun SelectedPointDetails(
  isLoading: Boolean,
  fiatCurrencyCode: String?,
  data: SelectedPointData.BtcPrice?,
  heroLockup: Boolean,
) {
  val shouldAnimateSelectedAmount = data?.isUserSelected != true
  val chartLoadingColor = WalletTheme.colors.subtleBackground
  val showPrimaryValueLoadingScrim = isLoading && data == null
  if (heroLockup) {
    // Icon over text, spaced like a form header (as on transaction details).
    Column(modifier = Modifier.fillMaxWidth()) {
      BitcoinPriceIcon()
      Spacer(modifier = Modifier.height(16.dp))
      SelectedPointText(
        types = HeroPriceTextTypes,
        isLoading = isLoading,
        fiatCurrencyCode = fiatCurrencyCode,
        data = data,
        shouldAnimateSelectedAmount = shouldAnimateSelectedAmount,
        chartLoadingColor = chartLoadingColor,
        showPrimaryValueLoadingScrim = showPrimaryValueLoadingScrim
      )
    }
  } else {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      SelectedPointText(
        isLoading = isLoading,
        fiatCurrencyCode = fiatCurrencyCode,
        data = data,
        shouldAnimateSelectedAmount = shouldAnimateSelectedAmount,
        chartLoadingColor = chartLoadingColor,
        showPrimaryValueLoadingScrim = showPrimaryValueLoadingScrim
      )
      BitcoinPriceIcon()
    }
  }
}

@Composable
private fun SelectedPointText(
  types: PriceTextTypes = PhonePriceTextTypes,
  isLoading: Boolean,
  fiatCurrencyCode: String?,
  data: SelectedPointData.BtcPrice?,
  shouldAnimateSelectedAmount: Boolean,
  chartLoadingColor: Color,
  showPrimaryValueLoadingScrim: Boolean,
) {
  Column(
    verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.Top)
  ) {
    Label(
      model = LabelModel.StringModel("Bitcoin price"),
      type = types.secondary,
      treatment = LabelTreatment.Secondary
    )
    val alpha by animateFloatAsState(
      targetValue = if (isLoading) 0f else 1f
    )
    val selectedAlpha by animateFloatAsState(
      targetValue = if (data?.isUserSelected == true) 0f else 1f
    )

    Box(
      modifier = Modifier
        .loadingScrim(
          isLoading = showPrimaryValueLoadingScrim,
          loadingColor = chartLoadingColor
        )
    ) {
      MeasureWithoutPlacement {
        // size the loader based on the expected value size, not displayed to user
        Label(
          model = LabelModel.StringModel("$ 00000.00"),
          type = types.price
        )
      }
      if (data?.primaryValue != null) {
        AnimatedAmountAutoResizedLabel(
          amount = AnimatedAmount(
            text = data.primaryText,
            value = data.primaryValue,
            animationKey = currencyCodeAnimationKey(fiatCurrencyCode)
          ),
          type = types.price,
          treatment = LabelTreatment.Primary,
          animate = shouldAnimateSelectedAmount,
          minTextSize = bitcoinPriceMinTextSize()
        )
      } else {
        Label(
          model = LabelModel.StringModel(data?.primaryText.orEmpty()),
          type = types.price,
          treatment = LabelTreatment.Primary
        )
      }
    }
    Row(
      horizontalArrangement = Arrangement.Start,
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier
        .loadingScrim(
          isLoading = isLoading,
          loadingColor = chartLoadingColor
        )
    ) {
      val retainedOrientation by produceState(
        (data?.direction ?: PriceDirection.STABLE).orientation,
        data
      ) {
        value = data?.direction?.orientation ?: value
      }

      val animatedPriceDirection by animateFloatAsState(
        targetValue = retainedOrientation,
        animationSpec = tween(200)
      )
      Image(
        imageVector = vectorResource(Res.drawable.small_icon_arrow_up),
        contentDescription = null,
        colorFilter = ColorFilter.tint(WalletTheme.colors.foreground60),
        modifier = Modifier
          .size(16.dp)
          // do not apply rotation animation when first appearing
          .thenIf(alpha < 1f) {
            Modifier.rotate(retainedOrientation)
          }
          .thenIf(alpha == 1f) {
            Modifier.rotate(animatedPriceDirection)
          }
      )
      Box {
        MeasureWithoutPlacement {
          // size the loader based on the expected value size, not displayed to user
          Label(
            model = LabelModel.StringModel("50.00% Past year"),
            type = types.secondary
          )
        }
        Row(
          horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
          Label(
            model = LabelModel.StringModel(data?.secondaryText.orEmpty()),
            type = types.secondary,
            treatment = LabelTreatment.Secondary
          )
          Label(
            model = LabelModel.StringModel(data?.secondaryTimePeriodText.orEmpty()),
            type = types.secondary,
            treatment = LabelTreatment.Secondary,
            modifier = Modifier.alpha(selectedAlpha)
          )
        }
      }
    }
  }
}

/** Label types for the price lockup: the price, and the label and change line around it. */
private data class PriceTextTypes(
  val price: LabelType,
  val secondary: LabelType,
)

private val PhonePriceTextTypes = PriceTextTypes(
  price = LabelType.Title1,
  secondary = LabelType.Body3Regular
)

/** Matches the hero amounts on Money Home and amount entry. */
private val HeroPriceTextTypes = PriceTextTypes(
  price = LabelType.Display2,
  secondary = LabelType.Body2Regular
)

@Composable
private fun BitcoinPriceIcon() {
  Box(
    modifier = Modifier
      .size(48.dp)
      .background(
        color = WalletTheme.colors.foreground,
        shape = CircleShape
      ),
    contentAlignment = Alignment.Center
  ) {
    IconImage(
      model = IconModel(
        iconImage = IconImage.LocalImage(BitcoinStroked),
        iconSize = IconSize.Regular
      ),
      color = WalletTheme.colors.background
    )
  }
}

@Composable
private fun bitcoinPriceMinTextSize(): TextUnit {
  return WalletTheme.labelStyle(
    type = LabelType.Body2Medium,
    treatment = LabelTreatment.Primary
  ).fontSize
}

private fun currencyCodeAnimationKey(currencyCode: String?): Long {
  return currencyCode?.hashCode()?.toLong() ?: BTC.textCode.code.hashCode().toLong()
}
