package build.wallet.partnerships

import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.flags.PartnerCountryFeatureFlag
import build.wallet.platform.settings.CountryCodeGuesserMock
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.getError
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.util.Locale
import build.wallet.store.KeyValueStoreFactory
import build.wallet.store.KeyValueStoreFactoryFake
import com.russhwolf.settings.coroutines.SuspendSettings

class PartnerCountryPreferenceRepositoryImplTests : FunSpec({
  val countryCodeGuesser = CountryCodeGuesserMock()
  val storeFactory = KeyValueStoreFactoryFake()
  val flag = PartnerCountryFeatureFlag(FeatureFlagDaoFake())
  fun repository(factory: KeyValueStoreFactory = storeFactory) =
    PartnerCountryPreferenceRepositoryImpl(factory, countryCodeGuesser, flag)

  beforeTest {
    storeFactory.clear()
    countryCodeGuesser.countryCode = "SG"
    flag.setFlagValue(BooleanFlag(true))
  }

  test("disabling rollout suspends a saved choice and re-enabling restores it") {
    val preference = repository()
    preference.set(PartnerCountryPreference.Selected("US")).shouldBe(Ok(Unit))
    preference.countryCode().shouldBe(Ok("US"))

    flag.setFlagValue(BooleanFlag(false))
    preference.countryCode().shouldBe(Ok("SG"))
    preference.get().shouldBe(Ok(PartnerCountryPreference.Selected("US")))
    countryCodeGuesser.countryCode = "XK"
    repository().countryCode().shouldBe(Ok("XK"))

    flag.setFlagValue(BooleanFlag(true))
    repository().countryCode().shouldBe(Ok("US"))
  }

  test("a saved choice can be cleared while rollout is disabled") {
    val preference = repository()
    preference.set(PartnerCountryPreference.Selected("US")).shouldBe(Ok(Unit))
    flag.setFlagValue(BooleanFlag(false))
    preference.set(PartnerCountryPreference.System).shouldBe(Ok(Unit))
    flag.setFlagValue(BooleanFlag(true))
    preference.get().shouldBe(Ok(PartnerCountryPreference.System))
    preference.countryCode().shouldBe(Ok("SG"))
  }

  test("disabled rollout preserves an empty device guess even with a saved choice") {
    repository().set(PartnerCountryPreference.Selected("US")).shouldBe(Ok(Unit))
    flag.setFlagValue(BooleanFlag(false))
    countryCodeGuesser.countryCode = ""
    repository().countryCode().shouldBe(Ok(""))
  }

  test("empty preferences preserve the existing country guess") {
    repository().get().shouldBe(Ok(PartnerCountryPreference.System))
    repository().countryCode().shouldBe(Ok("SG"))
  }

  test("selection survives repository recreation and wins over device changes") {
    repository().set(PartnerCountryPreference.Selected("gb")).shouldBe(Ok(Unit))
    countryCodeGuesser.countryCode = "PL"
    repository().get().shouldBe(Ok(PartnerCountryPreference.Selected("GB")))
    repository().countryCode().shouldBe(Ok("GB"))
  }

  test("returning to System removes the override and reads fresh device values") {
    val preference = repository()
    preference.set(PartnerCountryPreference.Selected("US")).shouldBe(Ok(Unit))
    preference.set(PartnerCountryPreference.System).shouldBe(Ok(Unit))
    preference.countryCode().shouldBe(Ok("SG"))
    countryCodeGuesser.countryCode = "GB"
    preference.countryCode().shouldBe(Ok("GB"))
    repository().get().shouldBe(Ok(PartnerCountryPreference.System))
  }

  listOf("XK", "419", "ZZ", "gb", "").forEach { code ->
    test("System uppercases device guess '$code' without restricting it to the picker list") {
      countryCodeGuesser.countryCode = code
      repository().countryCode().shouldBe(Ok(code.uppercase()))
      repository().systemCountryCode().shouldBe(code.uppercase().takeIf { it.isNotEmpty() })
    }
  }

  test("invalid manual selection preserves the previous selection") {
    repository().set(PartnerCountryPreference.Selected("US")).shouldBe(Ok(Unit))
    repository().set(PartnerCountryPreference.Selected("ZZ")).getError().shouldNotBeNull()
    repository().countryCode().shouldBe(Ok("US"))
  }

  test("a corrupt preference recovers to System and can be replaced") {
    storeFactory.store.putString("partner-country", "corrupt")
    repository().get().shouldBe(Ok(PartnerCountryPreference.System))
    repository().countryCode().shouldBe(Ok("SG"))
    repository().set(PartnerCountryPreference.Selected("GB")).shouldBe(Ok(Unit))
    repository().countryCode().shouldBe(Ok("GB"))
  }

  test("a preference stored with the wrong type is cleared and recovers to System") {
    storeFactory.store.putBoolean("partner-country", true)
    repository().get().shouldBe(Ok(PartnerCountryPreference.System))
    storeFactory.store.hasKey("partner-country").shouldBe(false)
    repository().get().shouldBe(Ok(PartnerCountryPreference.System))
    repository().set(PartnerCountryPreference.Selected("US")).shouldBe(Ok(Unit))
    repository().countryCode().shouldBe(Ok("US"))
  }

  test("a typed settings read that throws clears the corrupt preference") {
    storeFactory.store.putBoolean("partner-country", true)
    val factory = object : KeyValueStoreFactory {
      override suspend fun getOrCreate(storeName: String): SuspendSettings {
        val delegate = storeFactory.getOrCreate(storeName)
        return object : SuspendSettings by delegate {
          override suspend fun getStringOrNull(key: String): String? = throw ClassCastException("Wrong type")
        }
      }
    }
    repository(factory).get().shouldBe(Ok(PartnerCountryPreference.System))
    storeFactory.store.hasKey("partner-country").shouldBe(false)
    repository(factory).get().shouldBe(Ok(PartnerCountryPreference.System))
  }

  test("a cleanup error still recovers to System") {
    storeFactory.store.putBoolean("partner-country", true)
    val factory = object : KeyValueStoreFactory {
      override suspend fun getOrCreate(storeName: String): SuspendSettings {
        val delegate = storeFactory.getOrCreate(storeName)
        return object : SuspendSettings by delegate {
          override suspend fun remove(key: String) = error("Storage unavailable")
        }
      }
    }
    repository(factory).get().shouldBe(Ok(PartnerCountryPreference.System))
    repository(factory).countryCode().shouldBe(Ok("SG"))
  }

  test("a temporary read error preserves a valid saved preference") {
    storeFactory.store.putString("partner-country", "GB")
    val factory = object : KeyValueStoreFactory {
      override suspend fun getOrCreate(storeName: String): SuspendSettings {
        val delegate = storeFactory.getOrCreate(storeName)
        return object : SuspendSettings by delegate {
          override suspend fun getStringOrNull(key: String): String? = error("Storage unavailable")
        }
      }
    }
    repository(factory).get().shouldBe(Ok(PartnerCountryPreference.System))
    repository().get().shouldBe(Ok(PartnerCountryPreference.Selected("GB")))
  }

  test("unreadable preferences fall back to System but save errors remain visible") {
    val unavailableFactory = object : KeyValueStoreFactory {
      override suspend fun getOrCreate(storeName: String): SuspendSettings = error("Storage unavailable")
    }
    val preference = repository(unavailableFactory)
    preference.get().shouldBe(Ok(PartnerCountryPreference.System))
    preference.countryCode().shouldBe(Ok("SG"))
    preference.set(PartnerCountryPreference.Selected("GB")).getError().shouldNotBeNull()
  }

  test("corrupt preferences preserve an empty device guess") {
    storeFactory.store.putString("partner-country", "ZZ")
    countryCodeGuesser.countryCode = ""
    repository().countryCode().shouldBe(Ok(""))
  }

  test("the shared picker contains every ISO country and territory") {
    PartnerCountryCodes.all.shouldBe(Locale.getISOCountries().toSet())
  }
})
