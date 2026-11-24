package build.wallet.platform.settings

import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import java.util.Locale

@BitkeyInject(AppScope::class)
class CountryDisplayNameProviderImpl : CountryDisplayNameProvider {
  override fun countryName(countryCode: String): String = Locale("", countryCode).displayCountry
}
