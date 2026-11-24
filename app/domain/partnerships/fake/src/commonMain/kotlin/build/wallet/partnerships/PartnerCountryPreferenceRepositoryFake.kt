package build.wallet.partnerships

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result

class PartnerCountryPreferenceRepositoryFake : PartnerCountryPreferenceRepository {
  var preference: PartnerCountryPreference = PartnerCountryPreference.System
  var systemCountry: String? = "US"
  var isEnabled: Boolean = true
  var error: Error? = null

  override suspend fun get(): Result<PartnerCountryPreference, Error> = error?.let(::Err) ?: Ok(preference)

  override suspend fun set(preference: PartnerCountryPreference): Result<Unit, Error> {
    error?.let { return Err(it) }
    this.preference = preference
    return Ok(Unit)
  }

  override suspend fun countryCode(): Result<String, Error> {
    error?.let { return Err(it) }
    val saved = preference
    return if (isEnabled && saved is PartnerCountryPreference.Selected) {
      Ok(saved.countryCode)
    } else {
      Ok(systemCountry.orEmpty().uppercase())
    }
  }

  override fun systemCountryCode(): String? = systemCountry?.uppercase()

  fun reset() {
    preference = PartnerCountryPreference.System
    systemCountry = "US"
    isEnabled = true
    error = null
  }
}
