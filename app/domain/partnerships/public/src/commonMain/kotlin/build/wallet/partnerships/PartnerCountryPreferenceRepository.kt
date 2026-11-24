package build.wallet.partnerships

import com.github.michaelbull.result.Result

/**
 * Stores a local app preference, independent of account, server and Bitkey cloud-backup models.
 * OS backup and restore may retain the preference. Reads await local storage before using a saved choice.
 */
interface PartnerCountryPreferenceRepository {
  suspend fun get(): Result<PartnerCountryPreference, Error>

  suspend fun set(preference: PartnerCountryPreference): Result<Unit, Error>

  /** Uses the manual choice while rollout is enabled, or the device guess, uppercased without ISO filtering. */
  suspend fun countryCode(): Result<String, Error>

  /** The automatic suggestion from the shared device-country cache, independent of a manual choice. */
  fun systemCountryCode(): String?
}
