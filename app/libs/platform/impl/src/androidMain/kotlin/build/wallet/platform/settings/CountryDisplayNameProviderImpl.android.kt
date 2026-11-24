package build.wallet.platform.settings

import android.app.Application
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import java.util.Locale

@BitkeyInject(AppScope::class)
class CountryDisplayNameProviderImpl(
  private val application: Application,
) : CountryDisplayNameProvider {
  override fun countryName(countryCode: String): String = Locale("", countryCode)
    .getDisplayCountry(application.resources.configuration.locales.get(0))
}
