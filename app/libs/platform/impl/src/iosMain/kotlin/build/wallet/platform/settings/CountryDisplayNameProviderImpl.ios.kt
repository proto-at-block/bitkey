package build.wallet.platform.settings

import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import platform.Foundation.NSLocale
import platform.Foundation.NSLocaleCountryCode
import platform.Foundation.currentLocale

@BitkeyInject(AppScope::class)
class CountryDisplayNameProviderImpl : CountryDisplayNameProvider {
  override fun countryName(countryCode: String): String =
    NSLocale.currentLocale().displayNameForKey(NSLocaleCountryCode, countryCode) ?: countryCode
}
