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
import build.wallet.f8e.partnerships.GetTransferPartnerListF8eClient.Success
import build.wallet.ktor.result.HttpError
import build.wallet.ktor.result.NetworkingError
import build.wallet.ktor.result.RedactedRequestBody
import build.wallet.ktor.result.RedactedResponseBody
import build.wallet.ktor.result.bodyResult
import build.wallet.ktor.result.setRedactedBody
import build.wallet.partnerships.PartnerCountryPreferenceRepository
import build.wallet.partnerships.PartnerInfo
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.flatMap
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import io.ktor.client.request.post
import kotlinx.serialization.Serializable

@BitkeyInject(AppScope::class)
class GetTransferPartnerListF8eClientImpl(
  private val partnerCountryPreferenceRepository: PartnerCountryPreferenceRepository,
  private val f8eHttpClient: F8eHttpClient,
) : GetTransferPartnerListF8eClient {
  override suspend fun getTransferPartners(
    fullAccountId: FullAccountId,
    f8eEnvironment: F8eEnvironment,
  ): Result<Success, NetworkingError> {
    return partnerCountryPreferenceRepository.countryCode()
      .mapError { HttpError.UnhandledException(it) }
      .flatMap { country ->
        f8eHttpClient
          .authenticated()
          .bodyResult<ResponseBody> {
            post("/api/partnerships/transfers") {
              withDescription("Get partnerships transfer partners")
              withEnvironment(f8eEnvironment)
              withDeviceRegion(country)
              withAccountId(fullAccountId)
              setRedactedBody(
                RequestBody(
                  country
                )
              )
            }
          }
          .map { body -> Success(body.partners) }
      }
  }
}

@Serializable
private data class RequestBody(
  val country: String,
) : RedactedRequestBody

@Serializable
private data class ResponseBody(
  val partners: List<PartnerInfo>,
) : RedactedResponseBody
