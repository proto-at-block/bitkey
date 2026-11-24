package build.wallet.statemachine.settings.country

import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.flags.PartnerCountryFeatureFlag
import build.wallet.partnerships.PartnerCountryPreference
import build.wallet.partnerships.PartnerCountryCodes
import build.wallet.partnerships.PartnerCountryPreferenceRepositoryFake
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.platform.settings.CountryDisplayNameProviderFake
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.ui.awaitUntilBody
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class PartnerCountryUiStateMachineImplTests : FunSpec({
  val repository = PartnerCountryPreferenceRepositoryFake()
  val session = AppSessionManagerFake()
  val onBack = turbines.create<Unit>("country settings back")
  val props = PartnerCountryProps(onBack = { onBack.add(Unit) })
  val flag = PartnerCountryFeatureFlag(FeatureFlagDaoFake())
  val stateMachine = PartnerCountryUiStateMachineImpl(repository, CountryDisplayNameProviderFake(), session, flag)

  beforeTest {
    repository.reset()
    session.reset()
    flag.setFlagValue(BooleanFlag(true))
  }

  test("existing installations show System and the detected country") {
    stateMachine.test(props) {
      awaitUntilBody<PartnerCountryFormBodyModel> {
        preference.shouldBe(PartnerCountryPreference.System)
        systemCountryName.shouldBe("United States")
      }
    }
  }

  test("selecting a country saves before returning to Settings") {
    stateMachine.test(props) {
      awaitUntilBody<PartnerCountryFormBodyModel> {
        onSelect(PartnerCountryPreference.Selected("SG"))
      }
      awaitUntilBody<LoadingSuccessBodyModel> {}
      onBack.awaitItem()
      repository.preference.shouldBe(PartnerCountryPreference.Selected("SG"))
    }
  }

  test("System clears the manually selected country") {
    repository.preference = PartnerCountryPreference.Selected("SG")
    stateMachine.test(props) {
      awaitUntilBody<PartnerCountryFormBodyModel> {
        preference.shouldBe(PartnerCountryPreference.Selected("SG"))
        onSelect(PartnerCountryPreference.System)
      }
      awaitUntilBody<LoadingSuccessBodyModel> {}
      onBack.awaitItem()
      repository.preference.shouldBe(PartnerCountryPreference.System)
    }
  }

  test("search filters country names and leaves System accessible") {
    stateMachine.test(props) {
      awaitUntilBody<PartnerCountryFormBodyModel> { onQueryChange("Singapore") }
      awaitUntilBody<PartnerCountryFormBodyModel>(matching = { it.query == "Singapore" }) {
        val items = mainContentList.filterIsInstance<FormMainContentModel.ListGroup>().single().listGroupModel.items
        items.map { it.title }.shouldBe(listOf("System", "Singapore"))
      }
    }
  }

  test("a failed save keeps the previous preference and can be retried") {
    stateMachine.test(props) {
      awaitUntilBody<PartnerCountryFormBodyModel> {
        repository.error = Error("Storage unavailable")
        onSelect(PartnerCountryPreference.Selected("SG"))
      }
      awaitUntilBody<FormBodyModel>(matching = { it.header?.headline == "Couldn't save country" }) {
        repository.preference.shouldBe(PartnerCountryPreference.System)
        repository.error = null
        primaryButton!!.onClick()
      }
      awaitUntilBody<LoadingSuccessBodyModel> {}
      onBack.awaitItem()
      repository.preference.shouldBe(PartnerCountryPreference.Selected("SG"))
    }
  }

  test("returning to the foreground refreshes the automatic suggestion") {
    stateMachine.test(props) {
      awaitUntilBody<PartnerCountryFormBodyModel> {
        session.appDidEnterBackground()
        onQueryChange("United")
      }
      awaitUntilBody<PartnerCountryFormBodyModel>(matching = { it.query == "United" }) {
        repository.systemCountry = "SG"
        session.appDidEnterForeground()
      }
      awaitUntilBody<PartnerCountryFormBodyModel>(matching = { it.systemCountryName == "Singapore" }) {}
    }
  }

  test("disabled country selection keeps the saved country visible and allows clearing it") {
    repository.preference = PartnerCountryPreference.Selected("SG")
    flag.setFlagValue(BooleanFlag(false))
    stateMachine.test(props) {
      awaitUntilBody<PartnerCountryFormBodyModel> {
        countrySelectionEnabled.shouldBe(false)
        preference.shouldBe(PartnerCountryPreference.Selected("SG"))
        val items = mainContentList.filterIsInstance<FormMainContentModel.ListGroup>().single().listGroupModel.items
        items.map { it.title }.shouldBe(listOf("System", "Singapore"))
        items.last().enabled.shouldBe(false)
        items.last().sideText.shouldBe("Paused")
        items.last().onClick.shouldBe(null)
        items.first().onClick!!()
      }
      awaitUntilBody<LoadingSuccessBodyModel> {}
      onBack.awaitItem()
      repository.preference.shouldBe(PartnerCountryPreference.System)
    }
  }

  test("live flag updates pause and restore country selection without changing the saved choice") {
    repository.preference = PartnerCountryPreference.Selected("SG")
    stateMachine.test(props) {
      awaitUntilBody<PartnerCountryFormBodyModel> {}
      flag.setFlagValue(BooleanFlag(false))
      awaitUntilBody<PartnerCountryFormBodyModel>(matching = { !it.countrySelectionEnabled }) {
        preference.shouldBe(PartnerCountryPreference.Selected("SG"))
      }
      flag.setFlagValue(BooleanFlag(true))
      awaitUntilBody<PartnerCountryFormBodyModel>(matching = { it.countrySelectionEnabled }) {
        preference.shouldBe(PartnerCountryPreference.Selected("SG"))
        val items = mainContentList.filterIsInstance<FormMainContentModel.ListGroup>().single().listGroupModel.items
        items.size.shouldBe(PartnerCountryCodes.all.size + 1)
      }
    }
  }

  test("a selection from a stale enabled screen is ignored after the flag turns off") {
    repository.preference = PartnerCountryPreference.Selected("SG")
    stateMachine.test(props) {
      val oldBody = awaitUntilBody<PartnerCountryFormBodyModel> {}
      flag.setFlagValue(BooleanFlag(false))
      oldBody.onSelect(PartnerCountryPreference.Selected("US"))
      awaitUntilBody<PartnerCountryFormBodyModel>(matching = { !it.countrySelectionEnabled }) {
        repository.preference.shouldBe(PartnerCountryPreference.Selected("SG"))
      }
    }
  }
})
