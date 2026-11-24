package build.wallet.platform.settings

class CountryDisplayNameProviderFake : CountryDisplayNameProvider {
  override fun countryName(countryCode: String): String = when (countryCode) {
    "US" -> "United States"
    "SG" -> "Singapore"
    "GB" -> "United Kingdom"
    else -> countryCode
  }
}
