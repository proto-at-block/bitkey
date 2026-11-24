package build.wallet.partnerships

/** Country used only for discovering and quoting partner services, never proof of residence. */
sealed interface PartnerCountryPreference {
  data object System : PartnerCountryPreference

  data class Selected(val countryCode: String) : PartnerCountryPreference
}
