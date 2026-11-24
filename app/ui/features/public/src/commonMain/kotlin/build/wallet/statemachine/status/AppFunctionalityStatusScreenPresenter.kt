package build.wallet.statemachine.status

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import bitkey.ui.framework.Navigator
import bitkey.ui.framework.Screen
import bitkey.ui.framework.ScreenPresenter
import build.wallet.availability.*
import build.wallet.bitcoin.sync.ElectrumConfigService
import build.wallet.bitcoin.sync.ElectrumServerDetails
import build.wallet.bitcoin.sync.ElectrumServerPreferenceValue
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.logFailure
import build.wallet.statemachine.core.BodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.ScreenPresentationStyle
import build.wallet.statemachine.settings.full.electrum.SetElectrumServerProps
import build.wallet.statemachine.settings.full.electrum.SetElectrumServerUiStateMachine
import build.wallet.time.DateTimeFormatter
import build.wallet.time.TimeZoneProvider
import build.wallet.time.isThisYear
import build.wallet.time.isToday
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock
import kotlinx.datetime.toLocalDateTime

data class AppFunctionalityStatusScreen(
  val originScreen: Screen?,
) : Screen

@BitkeyInject(ActivityScope::class)
class AppFunctionalityStatusScreenPresenter(
  private val appFunctionalityService: AppFunctionalityService,
  private val dateTimeFormatter: DateTimeFormatter,
  private val timeZoneProvider: TimeZoneProvider,
  private val clock: Clock,
  private val electrumConfigService: ElectrumConfigService,
  private val setElectrumServerUiStateMachine: SetElectrumServerUiStateMachine,
) : ScreenPresenter<AppFunctionalityStatusScreen> {
  @Composable
  override fun model(
    navigator: Navigator,
    screen: AppFunctionalityStatusScreen,
  ): ScreenModel {
    val appFunctionalityStatus by remember {
      appFunctionalityService.status
    }.collectAsState()

    var lastProblematicBodyModel by remember { mutableStateOf<BodyModel?>(null) }
    var editingServer by remember { mutableStateOf<EditingServer?>(null) }
    val scope = rememberStableCoroutineScope()

    val close = { screen.originScreen?.let { navigator.goTo(it) } ?: navigator.exit() }

    LaunchedEffect(appFunctionalityStatus, screen.originScreen, editingServer) {
      // Don't close mid-edit, so the server editor can show its success screen.
      if (appFunctionalityStatus is AppFunctionalityStatus.FullFunctionality && editingServer == null) {
        close()
      }
    }

    editingServer?.let { editing ->
      return setElectrumServerUiStateMachine.model(
        SetElectrumServerProps(
          onClose = { editingServer = null },
          currentElectrumServerDetails = editing.currentServer,
          onSetServer = close
        )
      )
    }

    val currentBodyModel = when (val status = appFunctionalityStatus) {
      is AppFunctionalityStatus.LimitedFunctionality -> {
        val specificBodyModel = when (val cause = status.cause) {
          is InactiveApp -> InactiveAppInfoBodyModel(
            onClose = {
              screen.originScreen?.let { navigator.goTo(it) } ?: navigator.exit()
            }
          )
          is F8eUnreachable, is InternetUnreachable, is EmergencyExitMode,
          is BitcoinNetworkUnreachable,
          -> AppFunctionalityStatusBodyModel(
            status = status,
            cause = cause,
            onEditServer = if (cause.isCustomServerUnreachable()) {
              {
                scope.launch {
                  val preference = electrumConfigService.electrumServerPreference().first()
                  editingServer = EditingServer(
                    (preference as? ElectrumServerPreferenceValue.On)?.server?.electrumServerDetails
                  )
                }
              }
            } else {
              null
            },
            onUseDefaultServer = if (cause.isCustomServerUnreachable()) {
              {
                scope.launch {
                  electrumConfigService.disableCustomElectrumServer()
                    .onSuccess { close() }
                    .logFailure { "Failed to switch to the default Electrum server" }
                }
              }
            } else {
              null
            },
            dateFormatter = { date ->
              val dateTime = date.toLocalDateTime(timeZoneProvider.current())
              when {
                date.isToday(clock, timeZoneProvider) -> dateTimeFormatter.localTime(dateTime)
                date.isThisYear(clock, timeZoneProvider) -> dateTimeFormatter.shortDate(dateTime)
                else -> dateTimeFormatter.shortDateWithYear(dateTime)
              }
            },
            onClose = {
              screen.originScreen?.let { navigator.goTo(it) } ?: navigator.exit()
            }
          )
        }
        lastProblematicBodyModel = specificBodyModel
        specificBodyModel
      }
      is AppFunctionalityStatus.FullFunctionality ->
        lastProblematicBodyModel ?: InactiveAppInfoBodyModel(
          onClose = { screen.originScreen?.let { navigator.goTo(it) } ?: navigator.exit() }
        )
    }

    return ScreenModel(
      body = currentBodyModel,
      presentationStyle = ScreenPresentationStyle.Modal
    )
  }
}

private data class EditingServer(val currentServer: ElectrumServerDetails?)

private fun LimitedFunctionalityCause.isCustomServerUnreachable() =
  this is BitcoinNetworkUnreachable && usingCustomServer
