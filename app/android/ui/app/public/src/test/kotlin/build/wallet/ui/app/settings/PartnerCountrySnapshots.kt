package build.wallet.ui.app.settings

import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.partnerships.PartnerCountryPreference
import build.wallet.statemachine.settings.country.PartnerCountryFormBodyModel
import build.wallet.statemachine.settings.country.PartnerCountryOption
import build.wallet.ui.model.render
import io.kotest.core.spec.style.FunSpec

class PartnerCountrySnapshots : FunSpec({
  val paparazzi = paparazziExtension()
  val countries = listOf(
    PartnerCountryOption("AU", "Australia"),
    PartnerCountryOption("SG", "Singapore"),
    PartnerCountryOption("GB", "United Kingdom"),
    PartnerCountryOption("US", "United States")
  )

  test("System country") {
    paparazzi.snapshot {
      PartnerCountryFormBodyModel(
        preference = PartnerCountryPreference.System,
        systemCountryName = "Singapore",
        countries = countries,
        query = "",
        onQueryChange = {},
        onSelect = {},
        onBack = {}
      ).render()
    }
  }

  test("Selected country") {
    paparazzi.snapshot {
      PartnerCountryFormBodyModel(
        preference = PartnerCountryPreference.Selected("US"),
        systemCountryName = "Singapore",
        countries = countries,
        query = "United",
        onQueryChange = {},
        onSelect = {},
        onBack = {}
      ).render()
    }
  }

  test("Unknown System country") {
    paparazzi.snapshot {
      PartnerCountryFormBodyModel(
        preference = PartnerCountryPreference.System,
        systemCountryName = null,
        countries = countries,
        query = "",
        onQueryChange = {},
        onSelect = {},
        onBack = {}
      ).render()
    }
  }

  test("Paused country selection") {
    paparazzi.snapshot {
      PartnerCountryFormBodyModel(
        preference = PartnerCountryPreference.Selected("US"),
        systemCountryName = "Singapore",
        countries = countries,
        query = "",
        countrySelectionEnabled = false,
        onQueryChange = {},
        onSelect = {},
        onBack = {}
      ).render()
    }
  }
})
