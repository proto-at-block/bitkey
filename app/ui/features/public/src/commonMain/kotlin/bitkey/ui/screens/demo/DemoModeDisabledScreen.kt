package bitkey.ui.screens.demo

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import bitkey.ui.framework.Navigator
import bitkey.ui.framework.Screen
import bitkey.ui.framework.ScreenPresenter
import bitkey.ui.screens.demo.DemoCodeTrackerScreenId.DEMO_CODE_CONFIG
import build.wallet.analytics.events.screen.EventTrackerScreenInfo
import build.wallet.compose.collections.emptyImmutableList
import build.wallet.compose.collections.immutableListOf
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.LoggedOutCustomElectrumServerFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.statemachine.core.BodyModel
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.ScreenModel
import build.wallet.ui.app.core.form.FormScreen
import build.wallet.ui.components.alertdialog.AlertDialog
import build.wallet.ui.components.list.ListGroup
import build.wallet.ui.components.switch.SwitchCard
import build.wallet.ui.components.toolbar.Toolbar
import build.wallet.ui.model.alert.ButtonAlertModel
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.icon.IconTint
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListGroupStyle
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.list.ListItemModel
import build.wallet.ui.model.switch.SwitchCardModel
import build.wallet.ui.model.switch.SwitchModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel

data object DemoModeDisabledScreen : Screen

@BitkeyInject(ActivityScope::class)
class DemoModeDisabledScreenPresenter(
  private val loggedOutCustomElectrumServerFeatureFlag: LoggedOutCustomElectrumServerFeatureFlag,
) : ScreenPresenter<DemoModeDisabledScreen> {
  @Composable
  override fun model(
    navigator: Navigator,
    screen: DemoModeDisabledScreen,
  ): ScreenModel {
    val customElectrumServerEnabled by remember {
      loggedOutCustomElectrumServerFeatureFlag.flagValue()
    }.collectAsState()

    return EnableDemoModeBodyModel(
      onBack = { navigator.exit() },
      switchIsChecked = false,
      onSwitchCheckedChange = { navigator.goTo(DemoModeCodeEntryScreen) },
      disableAlertModel = null,
      onCustomElectrumServerClick = if (customElectrumServerEnabled.isEnabled()) {
        { navigator.goTo(LoggedOutCustomElectrumServerScreen) }
      } else {
        null
      }
    ).asRootScreen()
  }
}

/**
 * @property onCustomElectrumServerClick when non-null, shows an entry point to configure a custom
 * Electrum server before creating or restoring a wallet.
 */
data class EnableDemoModeBodyModel(
  override val onBack: () -> Unit,
  val switchIsChecked: Boolean,
  val disableAlertModel: ButtonAlertModel?,
  val onSwitchCheckedChange: (Boolean) -> Unit,
  val onCustomElectrumServerClick: (() -> Unit)? = null,
  override val eventTrackerScreenInfo: EventTrackerScreenInfo? =
    EventTrackerScreenInfo(DEMO_CODE_CONFIG),
) : BodyModel() {
  @Composable
  override fun render(modifier: Modifier) {
    val onBack = disableAlertModel?.onDismiss ?: onBack
    FormScreen(
      modifier = modifier,
      onBack = onBack,
      toolbarContent = {
        Toolbar(ToolbarModel(leadingAccessory = BackAccessory(onBack)))
      },
      mainContent = {
        val switchCardModel = SwitchCardModel(
          title = "Enable demo mode",
          subline = "Demo mode enables you to test the app without having a physical hardware device.",
          switchModel = SwitchModel(
            checked = switchIsChecked,
            onCheckedChange = onSwitchCheckedChange,
            testTag = "demo-mode-enable-toggle"
          ),
          actionRows = emptyImmutableList()
        )
        SwitchCard(model = switchCardModel)

        onCustomElectrumServerClick?.let { onClick ->
          Spacer(Modifier.height(24.dp))
          ListGroup(
            model = ListGroupModel(
              items = immutableListOf(
                ListItemModel(
                  leadingAccessory = ListItemAccessory.IconAccessory(
                    iconPadding = 12,
                    model = IconModel(
                      icon = Icon.Electrum,
                      iconSize = IconSize.Small
                    )
                  ),
                  title = "Custom Electrum Server",
                  onClick = onClick,
                  trailingAccessory = ListItemAccessory.drillIcon(IconTint.On30)
                )
              ),
              style = ListGroupStyle.CARD_ITEM
            )
          )
        }

        disableAlertModel?.let { alertModel ->
          AlertDialog(alertModel)
        }
      }
    )
  }
}
