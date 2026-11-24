package build.wallet.statemachine.settings.country

import androidx.compose.runtime.*
import build.wallet.analytics.events.screen.id.SettingsEventTrackerScreenId
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.PartnerCountryFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.partnerships.PartnerCountryCodes
import build.wallet.partnerships.PartnerCountryPreference
import build.wallet.partnerships.PartnerCountryPreferenceRepository
import build.wallet.platform.app.AppSessionManager
import build.wallet.platform.settings.CountryDisplayNameProvider
import build.wallet.statemachine.core.ButtonDataModel
import build.wallet.statemachine.core.ErrorData
import build.wallet.statemachine.core.ErrorFormBodyModel
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.settings.SettingsAppSegment
import com.github.michaelbull.result.mapBoth

@BitkeyInject(ActivityScope::class)
class PartnerCountryUiStateMachineImpl(
  private val repository: PartnerCountryPreferenceRepository,
  private val countryDisplayNameProvider: CountryDisplayNameProvider,
  private val appSessionManager: AppSessionManager,
  private val partnerCountryFeatureFlag: PartnerCountryFeatureFlag,
) : PartnerCountryUiStateMachine {
  @Composable
  override fun model(props: PartnerCountryProps): ScreenModel {
    var state: State by remember { mutableStateOf(State.Loading) }
    var query by remember { mutableStateOf("") }
    val sessionState by appSessionManager.appSessionState.collectAsState()
    val countrySelectionEnabled by remember { partnerCountryFeatureFlag.flagValue() }.collectAsState()
    val systemCountryName = remember(sessionState) {
      repository.systemCountryCode()?.let(countryDisplayNameProvider::countryName)
    }
    val countries = remember(sessionState) {
      PartnerCountryCodes.all.map { PartnerCountryOption(it, countryDisplayNameProvider.countryName(it)) }
        .sortedBy { it.name.lowercase() }
    }

    LaunchedEffect(state) {
      when (val current = state) {
        State.Loading -> repository.get().mapBoth(
          success = { state = State.Loaded(it) },
          failure = { state = State.Failed(it) }
        )
        is State.Saving -> repository.set(current.preference).mapBoth(
          success = { props.onBack() },
          failure = { state = State.Failed(it, current.preference) }
        )
        else -> Unit
      }
    }

    return when (val current = state) {
      State.Loading, is State.Saving -> LoadingBodyModel(
        id = SettingsEventTrackerScreenId.SETTINGS_PARTNER_COUNTRY,
        onBack = props.onBack
      ).asRootScreen()
      is State.Loaded -> PartnerCountryFormBodyModel(
        preference = current.preference,
        systemCountryName = systemCountryName,
        countries = countries,
        query = query,
        countrySelectionEnabled = countrySelectionEnabled.value,
        onQueryChange = { query = it },
        onSelect = {
          if (partnerCountryFeatureFlag.isEnabled() || it == PartnerCountryPreference.System) {
            state = State.Saving(it)
          }
        },
        onBack = props.onBack
      ).asRootScreen()
      is State.Failed -> ErrorFormBodyModel(
        title = if (current.retryPreference == null) "Couldn't load country" else "Couldn't save country",
        primaryButton = ButtonDataModel(
          text = "Try again",
          onClick = { state = current.retryPreference?.let { State.Saving(it) } ?: State.Loading }
        ),
        secondaryButton = ButtonDataModel(text = "Back", onClick = props.onBack),
        onBack = props.onBack,
        eventTrackerScreenId = SettingsEventTrackerScreenId.SETTINGS_PARTNER_COUNTRY,
        errorData = ErrorData(
          segment = SettingsAppSegment.PartnerCountry,
          actionDescription = "Updating partner country",
          cause = current.error
        )
      ).asRootScreen()
    }
  }

  private sealed interface State {
    data object Loading : State
    data class Loaded(val preference: PartnerCountryPreference) : State
    data class Saving(val preference: PartnerCountryPreference) : State
    data class Failed(val error: Error, val retryPreference: PartnerCountryPreference? = null) : State
  }
}
