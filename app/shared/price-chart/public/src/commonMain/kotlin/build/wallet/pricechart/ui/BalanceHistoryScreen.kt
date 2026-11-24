package build.wallet.pricechart.ui

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import build.wallet.money.currency.BTC
import build.wallet.pricechart.BalanceAt
import build.wallet.pricechart.BitcoinPriceDetailsBodyModel
import build.wallet.pricechart.SelectedPointData
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.LabelModel.StringModel
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.icon.IconImage
import build.wallet.ui.components.label.AnimatedAmount
import build.wallet.ui.components.label.AnimatedAmountAutoResizedLabel
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.label.labelStyle
import build.wallet.ui.components.label.loadingScrim
import build.wallet.ui.components.layout.MeasureWithoutPlacement
import build.wallet.ui.compose.thenIf
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.icon.IconTint
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import build.wallet.ui.tokens.LabelType.Body3Regular
import build.wallet.ui.tokens.LabelType.Title2

/**
 * Displays coming soon details and animated icon for Your balance screen.
 */
// Emits the data row and chart as siblings on purpose: the caller's Column applies
// Arrangement.spacedBy between them (same pattern as BitcoinPriceChartScreen).
@Suppress("MultipleEmitters")
@Composable
internal fun BalanceHistoryScreen(model: BitcoinPriceDetailsBodyModel) {
  BalanceHistorySummary(model = model)
  BalanceHistoryChart(model = model)
}

/**
 * The fiat and bitcoin balance for the selected (or latest) point, when there is balance data.
 * Shown side by side above the chart on compact windows. On expanded windows it's beside the
 * chart, where [heroLockup] stacks the two and sets them at hero sizes, like the bitcoin price.
 */
@Composable
internal fun BalanceHistorySummary(
  model: BitcoinPriceDetailsBodyModel,
  heroLockup: Boolean = false,
) {
  val showDataRow = model.isLoading || model.data.isNotEmpty()
  if (showDataRow) {
    val dataRowAlpha by animateFloatAsState(
      targetValue = 1f,
      animationSpec = tween(durationMillis = 200, easing = LinearOutSlowInEasing)
    )
    SelectedPointDetails(
      isLoading = model.isLoading,
      fiatCurrencyCode = model.fiatCurrencyCode,
      data = model.selectedPointData as? SelectedPointData.Balance,
      heroLockup = heroLockup,
      modifier = Modifier.alpha(dataRowAlpha)
    )
  }
}

/**
 * The balance history chart with the selected point's timestamp, or its loading, error and empty
 * wallet states. Fills the space it's given. [scrollEmptyState] lets the empty wallet message
 * scroll when it's taller than that space, so its buttons stay reachable with large text.
 */
@Composable
internal fun BalanceHistoryChart(
  model: BitcoinPriceDetailsBodyModel,
  scrollEmptyState: Boolean = false,
) {
  val showChart = model.data.isNotEmpty() && (!model.isLoading || model.preservePreviousChartWhileLoading)
  val alpha by animateFloatAsState(
    targetValue = if (showChart) 1f else 0f
  )
  when {
    model.failedToLoad -> LoadingErrorMessage()
    !showChart && model.isLoading -> Spacer(modifier = Modifier.fillMaxSize())
    model.data.isEmpty() && scrollEmptyState -> {
      BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            // Centered in the space when it fits, like the unscrolled message.
            .heightIn(min = maxHeight),
          verticalArrangement = Arrangement.Center,
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          EmptyWalletMessage(
            onBuy = model.onBuy,
            onTransfer = model.onTransfer
          )
        }
      }
    }
    model.data.isEmpty() -> {
      Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
      ) {
        EmptyWalletMessage(
          onBuy = model.onBuy,
          onTransfer = model.onTransfer
        )
      }
    }
    else -> {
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
          colorPrimary = WalletTheme.colors.yourBalancePrimary,
          formatYLabel = model.formatFiatValue,
          extractSecondaryYValue = { (it as? BalanceAt)?.balance ?: 0.0 },
          isInteractive = !model.isLoading,
          lineCornerRadius = 12.dp,
          modifier = Modifier
            .fillMaxSize()
            .alpha(alpha)
        )
      }
    }
  }
}

@Composable
private fun EmptyWalletMessage(
  onBuy: () -> Unit,
  onTransfer: () -> Unit,
) {
  Column(
    modifier = Modifier
      .background(WalletTheme.colors.background)
      .clip(RoundedCornerShape(20.dp))
      .border(
        BorderStroke(2.dp, WalletTheme.colors.foreground10),
        RoundedCornerShape(20.dp)
      )
      .padding(16.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    IconImage(
      model =
        IconModel(
          icon = Icon.DotBitcoin,
          iconSize = IconSize.Large,
          iconTint = IconTint.Foreground
        )
    )
    Label(
      modifier = Modifier.fillMaxWidth(),
      model = StringModel("Add bitcoin to track performance"),
      type = Title2,
      alignment = TextAlign.Center,
      treatment = LabelTreatment.Primary
    )
    Label(
      modifier = Modifier.fillMaxWidth(),
      model = StringModel("The value of your balance over time will be graphed and displayed here."),
      type = Body3Regular,
      alignment = TextAlign.Center,
      treatment = LabelTreatment.Secondary
    )
    Row(
      horizontalArrangement = Arrangement.SpaceEvenly,
      modifier = Modifier
        .fillMaxWidth()
        .padding(top = 8.dp)
        .padding(horizontal = 8.dp)
    ) {
      Button(
        modifier = Modifier.weight(0.5f),
        text = "Transfer",
        treatment = ButtonModel.Treatment.Secondary,
        onClick = StandardClick(onTransfer)
      )
      Spacer(Modifier.width(16.dp))
      Button(
        modifier = Modifier.weight(0.5f),
        text = "Buy",
        treatment = ButtonModel.Treatment.Primary,
        onClick = StandardClick(onBuy)
      )
    }
  }
}

@Composable
private fun SelectedPointDetails(
  isLoading: Boolean,
  fiatCurrencyCode: String?,
  data: SelectedPointData.Balance?,
  heroLockup: Boolean,
  modifier: Modifier = Modifier,
) {
  val shouldAnimateSelectedAmount = data?.isUserSelected != true
  val chartLoadingColor = WalletTheme.colors.subtleBackground
  val primaryFiatMeasurementText = data?.primaryFiatText.takeUnless {
    it.isNullOrBlank()
  } ?: "$ 00000.00"
  val primaryBtcMeasurementText = data?.primaryBtcText.takeUnless { it.isNullOrBlank() } ?: "500 sats"
  val selectedAlpha by animateFloatAsState(
    targetValue = if (data?.isUserSelected == true) 0f else 1f
  )
  val types = if (heroLockup) HeroBalanceTextTypes else PhoneBalanceTextTypes

  val fiatBalance: @Composable (Modifier) -> Unit = { columnModifier ->
    BalanceLockup(
      modifier = columnModifier,
      marker = {
        Spacer(
          modifier = Modifier
            .size(14.dp)
            .background(WalletTheme.colors.yourBalancePrimary, CircleShape)
        )
      },
      title = "Value ($fiatCurrencyCode)",
      text = data?.primaryFiatText.orEmpty(),
      animatedAmount = data?.primaryFiatValue
        ?.let { value ->
          AnimatedAmount(
            text = data.primaryFiatText,
            value = value,
            animationKey = currencyCodeAnimationKey(fiatCurrencyCode)
          )
        },
      measurementText = primaryFiatMeasurementText,
      changeText = data?.secondaryFiatText.orEmpty(),
      alignEnd = false,
      types = types,
      isLoading = isLoading,
      chartLoadingColor = chartLoadingColor,
      animateValueChanges = shouldAnimateSelectedAmount,
      changeAlpha = selectedAlpha
    )
  }
  val bitcoinBalance: @Composable (Modifier) -> Unit = { columnModifier ->
    BalanceLockup(
      modifier = columnModifier,
      marker = {
        Spacer(
          modifier = Modifier
            .size(14.dp)
            .background(
              color = WalletTheme.colors.subtleBackground,
              shape = RoundedCornerShape(4.dp)
            )
        )
      },
      title = "Bitcoin balance",
      text = data?.primaryBtcText.orEmpty(),
      animatedAmount = data?.primaryBtcValue
        ?.let { value ->
          AnimatedAmount(
            text = data.primaryBtcText,
            value = value,
            animationKey = currencyCodeAnimationKey(BTC.textCode.code)
          )
        },
      measurementText = primaryBtcMeasurementText,
      changeText = data?.secondaryBtcText.orEmpty(),
      // Stacked, both balances line up on the start edge.
      alignEnd = !heroLockup,
      types = types,
      isLoading = isLoading,
      chartLoadingColor = chartLoadingColor,
      animateValueChanges = shouldAnimateSelectedAmount,
      changeAlpha = selectedAlpha
    )
  }

  if (heroLockup) {
    Column(
      modifier = modifier.fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
      fiatBalance(Modifier)
      bitcoinBalance(Modifier)
    }
  } else {
    Row(
      modifier = modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      fiatBalance(Modifier.weight(1f))
      bitcoinBalance(Modifier.weight(1f))
    }
  }
}

/** Label types for a balance: the amount, the label above it and the change line below it. */
private data class BalanceTextTypes(
  val amount: LabelType,
  val label: LabelType,
  val change: LabelType,
)

private val PhoneBalanceTextTypes = BalanceTextTypes(
  amount = LabelType.Title1,
  label = Body3Regular,
  change = LabelType.Body4Regular
)

/** Matches the hero bitcoin price beside the chart. */
private val HeroBalanceTextTypes = BalanceTextTypes(
  amount = LabelType.Display2,
  label = LabelType.Body2Regular,
  change = LabelType.Body2Regular
)

/**
 * One balance: its [marker] and [title], the amount, and the change line below it. [alignEnd]
 * lines it up on the end edge, as the second of two side by side.
 */
@Composable
private fun BalanceLockup(
  marker: @Composable () -> Unit,
  title: String,
  text: String,
  animatedAmount: AnimatedAmount?,
  measurementText: String,
  changeText: String,
  alignEnd: Boolean,
  types: BalanceTextTypes,
  isLoading: Boolean,
  chartLoadingColor: Color,
  animateValueChanges: Boolean,
  changeAlpha: Float,
  modifier: Modifier = Modifier,
) {
  val textAlign = if (alignEnd) TextAlign.End else TextAlign.Start
  val contentAlignment = if (alignEnd) Alignment.CenterEnd else Alignment.CenterStart
  Column(
    modifier = modifier,
    verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.Top),
    horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start
  ) {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.Start)
    ) {
      marker()
      Label(
        model = StringModel(title),
        type = types.label,
        treatment = LabelTreatment.Secondary
      )
    }
    val amount: @Composable () -> Unit = {
      AutoSizingLabel(
        text = text,
        maxType = types.amount,
        minType = LabelType.Body2Medium,
        treatment = LabelTreatment.Primary,
        alignment = textAlign,
        animatedAmount = animatedAmount,
        animateValueChanges = animateValueChanges
      )
    }
    if (isLoading) {
      Box(
        modifier = Modifier
          .loadingScrim(
            isLoading = true,
            loadingColor = chartLoadingColor
          ),
        contentAlignment = contentAlignment
      ) {
        MeasureWithoutPlacement {
          Label(
            model = StringModel(measurementText),
            type = types.amount,
            alignment = textAlign
          )
        }
        amount()
      }
    } else {
      amount()
    }
    Box(
      contentAlignment = contentAlignment,
      modifier = Modifier
        .loadingScrim(
          isLoading = isLoading,
          loadingColor = chartLoadingColor
        )
        .alpha(changeAlpha)
        .thenIf(alignEnd) { Modifier.fillMaxWidth() }
    ) {
      MeasureWithoutPlacement {
        // size the loader based on the expected value size, not displayed to user
        Label(
          model = StringModel("+50.00% Past year"),
          type = types.label
        )
      }
      Label(
        model = StringModel(changeText),
        type = types.change,
        treatment = LabelTreatment.Secondary,
        alignment = textAlign
      )
    }
  }
}

@Composable
// ModifierReused is safe here because the modifier is sent to exactly one branch.
@Suppress("ModifierReused")
private fun AutoSizingLabel(
  text: String,
  maxType: LabelType,
  minType: LabelType,
  modifier: Modifier = Modifier,
  treatment: LabelTreatment = LabelTreatment.Primary,
  alignment: TextAlign = TextAlign.Start,
  animatedAmount: AnimatedAmount? = null,
  animateValueChanges: Boolean = false,
) {
  if (animatedAmount != null) {
    AnimatedAutoSizingLabel(
      animatedAmount = animatedAmount,
      modifier = modifier,
      maxType = maxType,
      minType = minType,
      treatment = treatment,
      alignment = alignment,
      animateValueChanges = animateValueChanges
    )
    return
  }

  PlainAutoSizingLabel(
    text = text,
    modifier = modifier,
    maxType = maxType,
    minType = minType,
    treatment = treatment,
    alignment = alignment
  )
}

@Composable
private fun AnimatedAutoSizingLabel(
  animatedAmount: AnimatedAmount,
  modifier: Modifier = Modifier,
  maxType: LabelType,
  minType: LabelType,
  treatment: LabelTreatment,
  alignment: TextAlign,
  animateValueChanges: Boolean,
) {
  AnimatedAmountAutoResizedLabel(
    amount = animatedAmount,
    modifier = modifier,
    type = maxType,
    alignment = alignment,
    treatment = treatment,
    animate = animateValueChanges,
    minTextSize = autoSizingLabelMinTextSize(minType, treatment, alignment)
  )
}

@Composable
private fun PlainAutoSizingLabel(
  text: String,
  modifier: Modifier = Modifier,
  maxType: LabelType,
  minType: LabelType,
  treatment: LabelTreatment,
  alignment: TextAlign,
) {
  var currentType by remember(text) { mutableStateOf(maxType) }

  Label(
    model = StringModel(text),
    type = currentType,
    treatment = treatment,
    alignment = alignment,
    modifier = modifier,
    maxLines = 1,
    overflow = TextOverflow.Clip,
    onTextLayout = { textLayoutResult: TextLayoutResult ->
      // If text is clipped (doesn't fit in one line) and we haven't reached minimum size
      if (textLayoutResult.hasVisualOverflow && currentType != minType) {
        // Try next smaller font size
        currentType = when (currentType) {
          LabelType.Title1 -> LabelType.Body1Medium
          LabelType.Body1Medium -> LabelType.Body2Medium
          else -> minType
        }
      }
    }
  )
}

@Composable
private fun autoSizingLabelMinTextSize(
  minType: LabelType,
  treatment: LabelTreatment,
  alignment: TextAlign,
): TextUnit {
  return WalletTheme.labelStyle(
    type = minType,
    treatment = treatment,
    alignment = alignment
  ).fontSize
}

private fun currencyCodeAnimationKey(currencyCode: String?): Long {
  return currencyCode?.hashCode()?.toLong() ?: 0L
}
