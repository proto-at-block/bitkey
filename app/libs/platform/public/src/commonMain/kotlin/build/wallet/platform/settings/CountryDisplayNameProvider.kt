package build.wallet.platform.settings

/** Localizes a country or territory name without using it to infer where a customer lives. */
interface CountryDisplayNameProvider {
  fun countryName(countryCode: String): String
}
