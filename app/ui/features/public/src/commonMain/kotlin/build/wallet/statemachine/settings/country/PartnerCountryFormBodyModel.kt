package build.wallet.statemachine.settings.country

import build.wallet.analytics.events.screen.id.SettingsEventTrackerScreenId
import build.wallet.compose.collections.immutableListOfNotNull
import build.wallet.partnerships.PartnerCountryPreference
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.icon.IconTint
import build.wallet.ui.model.input.TextFieldModel
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListGroupStyle
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.list.ListItemModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.BackAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.model.toolbar.ToolbarTitleModel
import kotlinx.collections.immutable.toImmutableList

data class PartnerCountryOption(val code: String, val name: String)

data class PartnerCountryFormBodyModel(
  val preference: PartnerCountryPreference,
  val systemCountryName: String?,
  val countries: List<PartnerCountryOption>,
  val query: String,
  val countrySelectionEnabled: Boolean = true,
  val onQueryChange: (String) -> Unit,
  val onSelect: (PartnerCountryPreference) -> Unit,
  override val onBack: () -> Unit,
) : FormBodyModel(
    id = SettingsEventTrackerScreenId.SETTINGS_PARTNER_COUNTRY,
    onBack = onBack,
    toolbar = ToolbarModel(
      leadingAccessory = BackAccessory(onClick = onBack),
      title = ToolbarTitleModel.Inline(title = "Partner country")
    ),
    header = FormHeaderModel(
      headline = null,
      sublineModel = LabelModel.StringModel(
        if (countrySelectionEnabled) {
          "Used to find available services for buying, selling, and transferring bitcoin."
        } else {
          "Country selection is temporarily unavailable. Your device country is used for partner services."
        }
      )
    ),
    mainContentList = immutableListOfNotNull(
      FormMainContentModel.TextInput(
        fieldModel = TextFieldModel(
          value = query,
          placeholderText = "Search countries",
          onValueChange = { value, _ -> onQueryChange(value) },
          keyboardType = TextFieldModel.KeyboardType.Default,
          focusByDefault = false
        )
      ).takeIf { countrySelectionEnabled },
      FormMainContentModel.ListGroup(
        listGroupModel = ListGroupModel(
          style = ListGroupStyle.NONE,
          items = (
            listOf(
              ListItemModel(
                title = "System",
                secondaryText = systemCountryName?.let { "Detected country: $it" }
                  ?: "Couldn't determine a country from your device",
                trailingAccessory = selectedAccessory(!countrySelectionEnabled || preference == PartnerCountryPreference.System),
                onClick = { onSelect(PartnerCountryPreference.System) }
              )
            ) + countries.filter {
              if (countrySelectionEnabled) {
                it.name.contains(query.trim(), ignoreCase = true) || it.code.equals(query.trim(), ignoreCase = true)
              } else {
                preference == PartnerCountryPreference.Selected(it.code)
              }
            }.map { country ->
              ListItemModel(
                title = country.name,
                trailingAccessory = selectedAccessory(
                  countrySelectionEnabled && preference == PartnerCountryPreference.Selected(country.code)
                ),
                sideText = if (countrySelectionEnabled) null else "Paused",
                enabled = countrySelectionEnabled,
                onClick = if (countrySelectionEnabled) {
                  { onSelect(PartnerCountryPreference.Selected(country.code)) }
                } else {
                  null
                }
              )
            }
            ).toImmutableList()
        )
      )
    ),
    primaryButton = null
  )

private fun selectedAccessory(selected: Boolean): ListItemAccessory? =
  if (selected) {
    ListItemAccessory.IconAccessory(
      model = IconModel(
        icon = Icon.SmallIconCheckFilled,
        iconSize = IconSize.Small,
        iconTint = IconTint.InverseBackground
      )
    )
  } else {
    null
  }
