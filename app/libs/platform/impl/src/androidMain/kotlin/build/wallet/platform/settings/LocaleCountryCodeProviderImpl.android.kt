package build.wallet.platform.settings

import android.app.Application
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject

@BitkeyInject(AppScope::class)
class LocaleCountryCodeProviderImpl(
  private val application: Application,
) : LocaleCountryCodeProvider {
  override fun countryCode(): String = application.resources.configuration.locales.get(0).country
}
