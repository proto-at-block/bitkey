package build.wallet.ui.components.amount

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.twoPaneEndPane
import build.wallet.ui.components.toolbar.AmountEntryToolbar
import build.wallet.ui.components.toolbar.AmountEntryToolbarHeight
import build.wallet.ui.components.toolbar.AmountEntryToolbarMiddleContent
import build.wallet.ui.components.toolbar.amountEntryBackgroundColor
import build.wallet.ui.components.toolbar.collapsibleToolbarTopPadding
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.system.BackHandler

/**
 * Expanded-window layout shared by the keypad amount entry screens (send, buy, spending limit).
 *
 * The [AmountEntryToolbar] spans the top, capped to [AdaptiveLayout.TwoPaneMaxWidth], with its
 * title centered over the right pane. The left pane holds [amountContent] (hero amount, currency
 * switch, notes), centered in the pane. The right pane holds [keypadContent], bottom-aligned so the keypad sits directly above
 * [footerContent], which is pinned to the bottom of the pane. Each pane scrolls on its own if it
 * overflows.
 *
 * Callers render their phone layout through `FormScreen` on compact windows and only use this on
 * [build.wallet.ui.components.layout.LayoutWidthClass.Expanded] windows.
 */
@Composable
internal fun AmountEntryTwoPaneScreen(
  modifier: Modifier = Modifier,
  onBack: (() -> Unit)?,
  toolbarModel: ToolbarModel,
  amountContent: @Composable ColumnScope.() -> Unit,
  keypadContent: @Composable ColumnScope.() -> Unit,
  footerContent: @Composable ColumnScope.() -> Unit,
) {
  onBack?.let {
    BackHandler(onBack = it)
  }

  val background = amountEntryBackgroundColor()
  val contentShadowHeight = 12.dp
  var toolbarHeightPx by remember { mutableIntStateOf(0) }
  Column(
    modifier = modifier
      .fillMaxSize()
      .background(background)
  ) {
    Box(modifier = Modifier.onSizeChanged { toolbarHeightPx = it.height }) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .wrapContentWidth(Alignment.CenterHorizontally)
          .widthIn(max = AdaptiveLayout.TwoPaneMaxWidth)
          .padding(horizontal = AdaptiveLayout.OuterPadding)
      ) {
        AmountEntryToolbar(model = toolbarModel.copy(title = null))
      }
      // The title centers over the keypad it describes, not across the whole window.
      BoxWithConstraints(
        modifier = Modifier
          .fillMaxWidth()
          .padding(top = collapsibleToolbarTopPadding())
      ) {
        val endPane = twoPaneEndPane(rowWidth = maxWidth)
        Box(
          modifier = Modifier
            .padding(start = endPane.start)
            .width(endPane.width)
            // A minimum, like the phone's toolbar, so both lines can grow with larger text.
            .heightIn(min = AmountEntryToolbarHeight),
          contentAlignment = Alignment.Center
        ) {
          AmountEntryToolbarMiddleContent(model = toolbarModel)
        }
      }
    }

    TwoPaneRow(
      modifier = Modifier.weight(1f),
      start = {
        // Centered on the screen's height, as if there were no toolbar above it, like a hero. The
        // keypad on the right stays pinned to the bottom, where thumbs reach it.
        Column(
          modifier = Modifier
            .align(Alignment.Center)
            .offset { IntOffset(0, -toolbarHeightPx / 2) }
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
          horizontalAlignment = Alignment.CenterHorizontally,
          content = amountContent
        )
      },
      end = {
        Column(modifier = Modifier.fillMaxSize()) {
          // verticalArrangement can't bottom-align inside a verticalScroll Column, so the Box does.
          Box(
            modifier = Modifier
              .weight(1f)
              .fillMaxWidth(),
            contentAlignment = Alignment.BottomCenter
          ) {
            Column(
              modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = contentShadowHeight),
              content = keypadContent
            )
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(contentShadowHeight)
                .align(Alignment.BottomCenter)
                .background(
                  brush = remember(background) {
                    Brush.verticalGradient(colors = listOf(Color.Transparent, background))
                  }
                )
            )
          }
          Column(
            modifier = Modifier.padding(top = 12.dp, bottom = AdaptiveLayout.FooterBottomPadding),
            content = footerContent
          )
        }
      }
    )
  }
}
