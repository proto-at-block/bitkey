package build.wallet.platform.settings

import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.logging.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.minutes

@BitkeyInject(AppScope::class)
class CountryCodeGuesserImpl(
  private val localeCountryCodeProvider: LocaleCountryCodeProvider,
  private val telephonyCountryCodeProvider: TelephonyCountryCodeProvider,
  private val clock: Clock,
) : CountryCodeGuesser {
  // Keep the country and its read time in one thread-safe snapshot for this synchronous API.
  private val cachedCountry = MutableStateFlow<CachedCountry?>(null)

  override fun countryCode(): String {
    val now = clock.now()
    val cached = cachedCountry.value
    if (cached != null && now >= cached.readAt && now - cached.readAt < 5.minutes) {
      return cached.countryCode
    }

    // Try to get the country code from the SIM but fall back to the locale.
    val countryCode = telephonyCountryCodeProvider.countryCode().ifEmpty {
      val localeCountryCode = localeCountryCodeProvider.countryCode()
      if (localeCountryCode.isEmpty()) {
        logError { "Locale country code provider returned empty string" }
      }
      localeCountryCode
    }
    cachedCountry.value = CachedCountry(countryCode, now)
    return countryCode
  }

  private data class CachedCountry(val countryCode: String, val readAt: Instant)
}
