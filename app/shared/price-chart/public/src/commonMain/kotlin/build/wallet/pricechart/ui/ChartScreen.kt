package build.wallet.pricechart.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import build.wallet.pricechart.BitcoinPriceDetailsBodyModel
import build.wallet.pricechart.ChartRange
import build.wallet.pricechart.ChartType
import build.wallet.statemachine.core.LabelModel
import build.wallet.ui.components.icon.Icon
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.label.textStyle
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClassFor
import build.wallet.ui.components.tab.CircularTabRow
import build.wallet.ui.components.toolbar.Toolbar
import build.wallet.ui.compose.getScreenSize
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import kotlinx.collections.immutable.toImmutableList
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun ChartScreen(
  modifier: Modifier = Modifier,
  model: BitcoinPriceDetailsBodyModel,
) {
  // Checks the screen width directly, so the chart's timestamp shows from the first frame.
  Box(modifier = modifier.fillMaxSize()) {
    when (layoutWidthClassFor(getScreenSize().width)) {
      LayoutWidthClass.Compact -> ChartScreenCompact(model = model)
      LayoutWidthClass.Expanded -> ChartScreenTwoPane(model = model)
    }
  }
}

@Composable
private fun ChartScreenCompact(model: BitcoinPriceDetailsBodyModel) {
  val showHistorySelector = model.showHistorySelector
  Column(
    modifier = Modifier
      .fillMaxSize()
      .padding(horizontal = 16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Toolbar(
      modifier = Modifier.fillMaxWidth(),
      model = model.toolbarModel
    )

    CircularTabRow(
      items = ChartType.entries.map { stringResource(it.label) }.toImmutableList(),
      selectedItemIndex = model.type.ordinal,
      onClick = { model.onChartTypeSelected(ChartType.entries[it]) }
    )

    Spacer(modifier = Modifier.height(4.dp))

    Column(
      modifier = Modifier.weight(1f).fillMaxWidth(),
      verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)
    ) {
      when (model.type) {
        ChartType.BALANCE -> BalanceHistoryScreen(model = model)
        ChartType.BTC_PRICE -> BitcoinPriceChartScreen(model = model)
      }
    }

    if (showHistorySelector) {
      Spacer(modifier = Modifier.height(36.dp))

      ChartHistorySelector(
        selectedHistory = model.range,
        onChartHistorySelected = model.onChartRangeSelected
      )

      Spacer(modifier = Modifier.height(18.dp))
    }
  }
}

/**
 * Expanded-window chart layout: the selected point's summary sits at the top of the left pane.
 * The right pane holds the chart type tabs at the top, the chart filling the space below them and
 * the range selector at the bottom. The toolbar spans both.
 */
@Composable
private fun ChartScreenTwoPane(model: BitcoinPriceDetailsBodyModel) {
  Column(modifier = Modifier.fillMaxSize()) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .wrapContentWidth(Alignment.CenterHorizontally)
        .widthIn(max = AdaptiveLayout.TwoPaneMaxWidth)
        .padding(horizontal = AdaptiveLayout.OuterPadding)
    ) {
      Toolbar(
        modifier = Modifier.fillMaxWidth(),
        model = model.toolbarModel
      )
    }

    TwoPaneRow(
      modifier = Modifier.weight(1f),
      start = {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
        ) {
          when (model.type) {
            ChartType.BALANCE -> BalanceHistorySummary(model = model, heroLockup = true)
            ChartType.BTC_PRICE -> BitcoinPriceSummary(model = model, heroLockup = true)
          }
        }
      },
      end = {
        Column(
          modifier = Modifier
            .fillMaxSize()
            // The chart fills the space between the tabs and the range selector, so the selector
            // rests the standard bottom margin above the edge without scrolling.
            .padding(bottom = AdaptiveLayout.FooterBottomPadding),
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          CircularTabRow(
            items = ChartType.entries.map { stringResource(it.label) }.toImmutableList(),
            selectedItemIndex = model.type.ordinal,
            onClick = { model.onChartTypeSelected(ChartType.entries[it]) }
          )

          Box(
            modifier = Modifier
              .weight(1f)
              .fillMaxWidth()
              .padding(top = 16.dp)
          ) {
            when (model.type) {
              ChartType.BALANCE -> BalanceHistoryChart(model = model, scrollEmptyState = true)
              ChartType.BTC_PRICE -> BitcoinPriceChart(model = model)
            }
          }

          if (model.showHistorySelector) {
            Spacer(modifier = Modifier.height(24.dp))
            ChartHistorySelector(
              selectedHistory = model.range,
              onChartHistorySelected = model.onChartRangeSelected
            )
          }
        }
      }
    )
  }
}

private val BitcoinPriceDetailsBodyModel.showHistorySelector: Boolean
  get() = type == ChartType.BTC_PRICE || isLoading || data.isNotEmpty()

@Composable
internal fun LoadingErrorMessage() {
  Column(
    modifier = Modifier.fillMaxSize(),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center
  ) {
    Icon(
      modifier = Modifier,
      icon = build.wallet.statemachine.core.Icon.CloudError,
      size = IconSize.Large,
      color = WalletTheme.colors.foreground30
    )
    Label(
      model = LabelModel.StringModel("It looks like something went wrong"),
      type = LabelType.Body3Regular,
      treatment = LabelTreatment.Disabled
    )
  }
}

/**
 * Displays a row of buttons to select a [ChartRange].
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ChartHistorySelector(
  selectedHistory: ChartRange,
  onChartHistorySelected: (ChartRange) -> Unit = {},
) {
  val updatedSelectedHistory by rememberUpdatedState(selectedHistory)
  val updatedOnChartHistorySelected by rememberUpdatedState(onChartHistorySelected)
  Row(
    modifier = Modifier
      .fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
    verticalAlignment = Alignment.CenterVertically
  ) {
    ChartRange.entries.forEach { entry ->
      val isSelected by remember {
        derivedStateOf { entry == updatedSelectedHistory }
      }
      val circleColor by animateColorAsState(
        targetValue = if (isSelected) {
          WalletTheme.colors.secondary
        } else {
          WalletTheme.colors.secondary.copy(alpha = 0f)
        }
      )
      val circleRadius by animateDpAsState(
        targetValue = if (isSelected) 22.dp else 18.dp
      )
      Box(
        modifier = Modifier
          .clickable(
            // clip ripple toc fill background shape
            interactionSource = remember { MutableInteractionSource() },
            indication = null
          ) { updatedOnChartHistorySelected(entry) }
          .padding(8.dp),
        contentAlignment = Alignment.Center
      ) {
        Label(
          modifier = Modifier
            .drawBehind {
              drawCircle(
                color = circleColor,
                radius = circleRadius.toPx()
              )
            },
          text = stringResource(entry.label),
          style = WalletTheme.textStyle(
            type = if (isSelected) LabelType.Body2Bold else LabelType.Body3Regular,
            treatment = if (isSelected) LabelTreatment.Primary else LabelTreatment.Secondary,
            textColor = WalletTheme.colors.foreground
          ).copy(lineHeight = TextUnit.Unspecified)
        )
        if (!isSelected) {
          Label(
            text = stringResource(entry.label),
            modifier = Modifier.semantics { hideFromAccessibility() },
            style = WalletTheme.textStyle(
              type = LabelType.Body2Bold,
              treatment = LabelTreatment.Unspecified,
              textColor = Color.Transparent
            )
          )
        }
      }
    }
  }
}
