package build.wallet.f8e.partnerships

import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.client.F8eHttpClient
import build.wallet.f8e.client.plugins.withAccountId
import build.wallet.f8e.client.plugins.withEnvironment
import build.wallet.f8e.client.plugins.withDeviceRegion
import build.wallet.f8e.logging.withDescription
import build.wallet.ktor.result.HttpError
import build.wallet.ktor.result.NetworkingError
import build.wallet.ktor.result.RedactedResponseBody
import build.wallet.ktor.result.bodyResult
import build.wallet.money.currency.FiatCurrency
import build.wallet.partnerships.PartnerCountryPreferenceRepository
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.flatMap
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@BitkeyInject(AppScope::class)
class GetPurchaseOptionsF8eClientImpl(
  private val partnerCountryPreferenceRepository: PartnerCountryPreferenceRepository,
  private val f8eHttpClient: F8eHttpClient,
) : GetPurchaseOptionsF8eClient {
  override suspend fun purchaseOptions(
    fullAccountId: FullAccountId,
    f8eEnvironment: F8eEnvironment,
    currency: FiatCurrency,
  ): Result<PurchaseOptions, NetworkingError> {
    return partnerCountryPreferenceRepository.countryCode()
      .mapError { HttpError.UnhandledException(it) }
      .flatMap { country ->
        f8eHttpClient
          .authenticated()
          .bodyResult<PurchaseOptionsResponseBody> {
            get("/api/partnerships/purchases/options") {
              withEnvironment(f8eEnvironment)
              withDeviceRegion(country)
              withAccountId(fullAccountId)
              parameter("country", country)
              parameter("fiat_currency", currency.textCode.code.uppercase())
              withDescription("Get partnerships purchase options")
            }
          }
          .map { it.purchaseOptions }
      }
  }
}

@Serializable
private data class PurchaseOptionsResponseBody(
  @SerialName("purchase_options")
  val purchaseOptions: PurchaseOptions,
) : RedactedResponseBody
