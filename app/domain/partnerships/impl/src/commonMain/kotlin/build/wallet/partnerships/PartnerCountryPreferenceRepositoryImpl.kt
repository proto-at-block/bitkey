package build.wallet.partnerships

import build.wallet.catchingResult
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.PartnerCountryFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.logging.logError
import build.wallet.logging.logFailure
import build.wallet.platform.settings.CountryCodeGuesser
import build.wallet.store.KeyValueStoreFactory
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.map
import com.github.michaelbull.result.getOr
import com.github.michaelbull.result.getOrElse
import com.github.michaelbull.result.mapError
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@BitkeyInject(AppScope::class)
class PartnerCountryPreferenceRepositoryImpl(
  private val keyValueStoreFactory: KeyValueStoreFactory,
  private val countryCodeGuesser: CountryCodeGuesser,
  private val partnerCountryFeatureFlag: PartnerCountryFeatureFlag,
) : PartnerCountryPreferenceRepository {
  private val lock = Mutex()

  override suspend fun get(): Result<PartnerCountryPreference, Error> = lock.withLock {
    Ok(
      catchingResult readPreference@{
        val store = keyValueStoreFactory.getOrCreate(STORE_NAME)
        if (!store.hasKey(COUNTRY_KEY)) return@readPreference PartnerCountryPreference.System
        val storedValue = catchingResult { store.getStringOrNull(COUNTRY_KEY) }
          .getOrElse { error ->
            if (error !is ClassCastException) {
              logError(throwable = error) { "Could not read partner country preference; using System" }
              return@readPreference PartnerCountryPreference.System
            }
            null
          }
        val country = storedValue?.let(PartnerCountryCodes::normalize)
        if (country == null) {
          logError { "Invalid partner country preference; using System" }
          catchingResult { store.remove(COUNTRY_KEY) }
            .logFailure { "Could not clear invalid partner country preference" }
        }
        country?.let { PartnerCountryPreference.Selected(it) } ?: PartnerCountryPreference.System
      }
        .logFailure { "Could not read partner country preference; using System" }
        .getOr(PartnerCountryPreference.System)
    )
  }

  override suspend fun set(preference: PartnerCountryPreference): Result<Unit, Error> = catchingResult {
    lock.withLock {
      val store = keyValueStoreFactory.getOrCreate(STORE_NAME)
      when (preference) {
        PartnerCountryPreference.System -> store.remove(COUNTRY_KEY)
        is PartnerCountryPreference.Selected -> {
          val code = requireNotNull(PartnerCountryCodes.normalize(preference.countryCode)) {
            "Partner country must be an ISO 3166-1 alpha-2 code"
          }
          store.putString(COUNTRY_KEY, code)
        }
      }
    }
  }.mapError { Error("Could not save country preference", it) }

  override suspend fun countryCode(): Result<String, Error> = get().map { preference ->
    // Suspend the override without deleting it, so re-enabling rollout restores the saved choice.
    if (preference is PartnerCountryPreference.Selected && partnerCountryFeatureFlag.isEnabled()) {
      preference.countryCode
    } else {
      // Normalize casing without filtering out codes outside the manual picker's ISO list.
      countryCodeGuesser.countryCode().uppercase()
    }
  }

  override fun systemCountryCode(): String? {
    return countryCodeGuesser.countryCode().uppercase().takeIf { it.isNotEmpty() }
  }

  private companion object {
    const val STORE_NAME = "PartnerCountryPreferenceStore"
    const val COUNTRY_KEY = "partner-country"
  }
}
