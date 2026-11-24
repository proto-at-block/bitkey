package bitkey.ui.screens.demo

import androidx.compose.runtime.Composable
import bitkey.ui.framework.Navigator
import bitkey.ui.framework.Screen
import bitkey.ui.framework.ScreenPresenter
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.settings.full.electrum.CustomElectrumServerProps
import build.wallet.statemachine.settings.full.electrum.CustomElectrumServerSettingUiStateMachine

/**
 * Custom Electrum server settings, reachable before a wallet exists (via the hidden logo tap on
 * the welcome screen). The Electrum preference is app-global, so a server set here is used from the
 * first wallet sync after creating or restoring a wallet.
 */
data object LoggedOutCustomElectrumServerScreen : Screen

@BitkeyInject(ActivityScope::class)
class LoggedOutCustomElectrumServerScreenPresenter(
  private val customElectrumServerSettingUiStateMachine: CustomElectrumServerSettingUiStateMachine,
) : ScreenPresenter<LoggedOutCustomElectrumServerScreen> {
  @Composable
  override fun model(
    navigator: Navigator,
    screen: LoggedOutCustomElectrumServerScreen,
  ): ScreenModel {
    return customElectrumServerSettingUiStateMachine.model(
      props = CustomElectrumServerProps(
        onBack = { navigator.goTo(DemoModeDisabledScreen) }
      )
    )
  }
}
