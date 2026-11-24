package build.wallet.ui.app.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import build.wallet.statemachine.settings.SettingsBodyModel
import build.wallet.ui.app.core.form.FormScreenLargeTitleBlock
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.Divider
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.list.ListItem
import build.wallet.ui.components.toolbar.CollapsibleToolbar
import build.wallet.ui.components.toolbar.collapsibleToolbarReservedHeight
import build.wallet.ui.components.toolbar.CollapsibleToolbarTitleCollapseRange
import build.wallet.ui.components.toolbar.LinearInlineTitleAlpha
import build.wallet.ui.components.toolbar.Toolbar
import build.wallet.ui.model.icon.IconBackgroundType.Transient
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.icon.IconTint
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.toolbar.inlineTitle
import build.wallet.ui.system.BackHandler
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType

@Composable
fun SettingsScreen(
  modifier: Modifier = Modifier,
  model: SettingsBodyModel,
) {
  BackHandler(onBack = model.onBack)
  val scrollState = rememberScrollState()
  val collapseRangePx = with(LocalDensity.current) { CollapsibleToolbarTitleCollapseRange.toPx() }
  val title = model.toolbarModel.inlineTitle?.title ?: "Settings"

  val collapseProgress by remember(scrollState, collapseRangePx) {
    derivedStateOf {
      if (collapseRangePx <= 0f) {
        0f
      } else {
        (scrollState.value / collapseRangePx).coerceIn(0f, 1f)
      }
    }
  }

  BoxWithConstraints(
    modifier = modifier
      .fillMaxSize()
      .background(WalletTheme.colors.background)
      .imePadding()
  ) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      SettingsScreenTwoPane(
        model = model,
        title = title,
        scrollState = scrollState
      )
      return@BoxWithConstraints
    }

    Column(
      modifier = Modifier
        .fillMaxSize()
        .verticalScroll(scrollState)
        .padding(horizontal = SETTINGS_HORIZONTAL_PADDING)
    ) {
      SettingsScreenContent(
        model = model,
        title = title,
        collapseProgress = { collapseProgress }
      )
    }

    CollapsibleToolbar(
      toolbarModel = model.toolbarModel,
      title = model.toolbarModel.inlineTitle?.title ?: title,
      collapseProgress = { collapseProgress },
      horizontalPadding = SETTINGS_HORIZONTAL_PADDING,
      inlineTitleAlpha = LinearInlineTitleAlpha
    )
  }
}

/**
 * Expanded-window settings: the large title sits at the top of the left pane, as on forms, and the
 * sections scroll in the right pane. The toolbar keeps its accessories in the outer corners.
 */
@Composable
private fun SettingsScreenTwoPane(
  model: SettingsBodyModel,
  title: String,
  scrollState: ScrollState,
) {
  Column(modifier = Modifier.fillMaxSize()) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .wrapContentWidth(Alignment.CenterHorizontally)
        .widthIn(max = AdaptiveLayout.TwoPaneMaxWidth)
        .padding(horizontal = AdaptiveLayout.OuterPadding)
    ) {
      Toolbar(model = model.toolbarModel.copy(title = null))
    }
    TwoPaneRow(
      modifier = Modifier.weight(1f),
      start = {
        FormScreenLargeTitleBlock(eyebrow = null, title = title)
      }
    ) {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .verticalScroll(scrollState)
          // Lines the first section header up with the top of the title.
          .padding(top = SETTINGS_LARGE_TITLE_TOP_SPACING - SETTINGS_SECTION_HEADER_TOP_PADDING)
          // Inside the scroll, so the list runs to the bottom edge and rests this far above it.
          .padding(bottom = AdaptiveLayout.FooterBottomPadding),
        verticalArrangement = Arrangement.spacedBy(32.dp)
      ) {
        SettingsSections(model = model)
      }
    }
  }
}

/** Toolbar spacer, large title and sections, shared by the compact and expanded layouts. */
@Suppress("MultipleEmitters")
@Composable
private fun SettingsScreenContent(
  model: SettingsBodyModel,
  title: String,
  collapseProgress: () -> Float,
) {
  // Reserved space for the fixed top toolbar.
  Spacer(modifier = Modifier.height(collapsibleToolbarReservedHeight(model.toolbarModel)))
  Label(
    modifier = Modifier
      .padding(top = SETTINGS_LARGE_TITLE_TOP_SPACING)
      .graphicsLayer { alpha = 1f - collapseProgress() },
    text = title,
    type = LabelType.Display3
  )
  Column(
    modifier = Modifier.padding(top = 16.dp, bottom = 24.dp),
    verticalArrangement = Arrangement.spacedBy(32.dp)
  ) {
    SettingsSections(model = model)
  }
}

@Composable
private fun SettingsSections(model: SettingsBodyModel) {
  for (sectionModel in model.sectionModels) {
    SettingsSection(model = sectionModel)
  }
}

@Composable
private fun SettingsSection(
  model: SettingsBodyModel.SectionModel,
) {
  Column {
    // Section title
    Label(
      modifier = Modifier.padding(top = SETTINGS_SECTION_HEADER_TOP_PADDING),
      text = model.sectionHeaderTitle,
      treatment = LabelTreatment.Secondary,
      type = LabelType.Body3Mono
    )

    // Section rows
    for (rowModel in model.rowModels) {
      ListItem(
        title = rowModel.title,
        contentSpacing = 12.dp,
        titleType = LabelType.Body2MonoCaps,
        titleTreatment = if (rowModel.isDisabled) LabelTreatment.Disabled else LabelTreatment.Primary,
        leadingAccessory =
          ListItemAccessory.IconAccessory(
            model =
              IconModel(
                icon = rowModel.icon,
                iconSize = IconSize.Accessory,
                iconBackgroundType = Transient,
                iconTint = if (rowModel.isDisabled) IconTint.On10 else null
              )
          ),
        trailingAccessory =
          ListItemAccessory.drillIcon(
            tint = IconTint.On30,
            iconSize = IconSize.Accessory
          ).takeIf { !rowModel.isDisabled },
        onClick = rowModel.onClick,
        coachmarkLabel = rowModel.coachmarkLabelModel
      )
      Divider(
        color = WalletTheme.colors.subtleBackground
      )
    }
  }
}

private val SETTINGS_HORIZONTAL_PADDING: Dp = 20.dp
private val SETTINGS_LARGE_TITLE_TOP_SPACING: Dp = 24.dp
private val SETTINGS_SECTION_HEADER_TOP_PADDING: Dp = 8.dp
