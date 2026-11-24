package build.wallet.f8e.mobilepay

import bitkey.f8e.privilegedactions.PrivilegedActionInstance
import bitkey.f8e.privilegedactions.PrivilegedActionType
import bitkey.f8e.privilegedactions.toPrimitive
import bitkey.verification.TxVerificationApproval
import bitkey.verification.VerificationRequiredError
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.client.F8eHttpClient
import build.wallet.f8e.client.plugins.withAccountId
import build.wallet.f8e.client.plugins.withEnvironment
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClient.Companion.MAX_SIGN_TRANSACTIONS_PAGE_SIZE
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClientImpl.SignTransactionResponse.StatusCode.Companion.SIGNED
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClientImpl.SignTransactionResponse.StatusCode.Companion.VERIFICATION_REQUIRED
import build.wallet.ktor.result.HttpError
import build.wallet.ktor.result.RedactedRequestBody
import build.wallet.ktor.result.RedactedResponseBody
import build.wallet.ktor.result.bodyResult
import build.wallet.ktor.result.setRedactedBody
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.binding
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.flatMap
import com.github.michaelbull.result.fold
import com.github.michaelbull.result.get
import com.github.michaelbull.result.map
import com.github.michaelbull.result.mapError
import com.github.michaelbull.result.orElse
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.jvm.JvmInline

@BitkeyInject(AppScope::class)
class MobilePaySigningF8eClientImpl(
  private val f8eHttpClient: F8eHttpClient,
) : MobilePaySigningF8eClient {
  override suspend fun signWithSpecificKeyset(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    psbt: Psbt,
    grant: TxVerificationApproval?,
  ): Result<Psbt, Error> {
    return f8eHttpClient.authenticated()
      .bodyResult<SignTransactionResponse> {
        post("/api/accounts/${fullAccountId.serverId}/keysets/$keysetId/sign-transaction") {
          withEnvironment(f8eEnvironment)
          withAccountId(fullAccountId)
          setRedactedBody(
            SignTransactionRequest(
              psbt = psbt.base64,
              grant = grant
            )
          )
        }
      }
      .mapError { it.toChangeCommitmentError() }
      .flatMap { body ->
        when (body) {
          is SignTransactionResponse.SignedResponse -> when (body.status) {
            null, SIGNED -> Ok(psbt.copy(base64 = requireNotNull(body.signedPsbt)))
            VERIFICATION_REQUIRED -> Err(VerificationRequiredError)
            else -> Err(Error("Unexpected status code: ${body.status.code}"))
          }
          is SignTransactionResponse.PrivilegedActionInstanceResponse ->
            Err(body.privilegedActionInstance.toSigningError())
        }
      }
  }

  override suspend fun signTransactions(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    psbts: List<Psbt>,
  ): Result<List<SignTransactionsResult>, Error> {
    require(psbts.size in 1..MAX_SIGN_TRANSACTIONS_PAGE_SIZE) {
      "A page holds 1 to $MAX_SIGN_TRANSACTIONS_PAGE_SIZE PSBTs, not ${psbts.size}"
    }
    return f8eHttpClient.authenticated()
      .bodyResult<SignTransactionsResponse> {
        post("/api/accounts/${fullAccountId.serverId}/keysets/$keysetId/sign-transactions") {
          withEnvironment(f8eEnvironment)
          withAccountId(fullAccountId)
          setRedactedBody(SignTransactionsRequest(psbts = psbts.map { it.base64 }))
        }
      }
      .fold(
        success = { it.toResults(psbts) },
        failure = { error ->
          when {
            // An old server has no batch route (404), and its kill switch answers 403.
            error.isClientError(HttpStatusCode.NotFound, HttpStatusCode.Forbidden) ->
              signEachPsbt(f8eEnvironment, fullAccountId, keysetId, psbts)
            error.isActiveKeysetChanged() -> Err(ActiveKeysetChangedError)
            else -> Err(Error("Failed to sign a page of sweep transactions", error))
          }
        }
      )
  }

  /** Signs each PSBT of a page on the single route, with the batch route's results. */
  private suspend fun signEachPsbt(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    psbts: List<Psbt>,
  ): Result<List<SignTransactionsResult>, Error> =
    coroutineBinding {
      psbts.map { psbt ->
        signWithSpecificKeyset(f8eEnvironment, fullAccountId, keysetId, psbt)
          .map<Psbt, Error, SignTransactionsResult> { SignTransactionsResult.Signed(txid = psbt.id, psbt = it) }
          .orElse { it.toSinglePsbtResult() }
          .bind()
      }
    }

  /**
   * The batch route's result for a single-route failure. Only a sanctions verdict (451) is
   * rejected, since it's the one answer that stays the same for the same PSBT. A 400 is
   * returned for spend rule failures but also for faults that pass, such as the sanctions
   * screener being down, so it's safe to send again, like a server or network failure.
   * Anything else fails the page.
   */
  private suspend fun Error.toSinglePsbtResult(): Result<SignTransactionsResult, Error> =
    when {
      isActiveKeysetChanged() -> Err(ActiveKeysetChangedError)
      isClientError(UNAVAILABLE_FOR_LEGAL_REASONS) -> Ok(SignTransactionsResult.Rejected(code = SANCTIONED_ADDRESS))
      isClientError(HttpStatusCode.BadRequest) ||
        this is HttpError.ServerError ||
        this is HttpError.NetworkError -> Ok(SignTransactionsResult.NotProcessed)
      else -> Err(this)
    }

  private fun SignTransactionsResponse.toResults(
    psbts: List<Psbt>,
  ): Result<List<SignTransactionsResult>, Error> =
    when (this) {
      is SignTransactionsResponse.Pending -> Err(privilegedActionInstance.toSigningError())
      is SignTransactionsResponse.Results -> binding {
        val byIndex = results.associateBy { it.index }
        // A PSBT the server didn't answer for wasn't signed, so it's safe to send again.
        psbts.mapIndexed { index, psbt ->
          byIndex[index]?.toResult(psbt)?.bind() ?: SignTransactionsResult.NotProcessed
        }
      }
    }

  private fun TransactionResultBody.toResult(sent: Psbt): Result<SignTransactionsResult, Error> =
    when (status) {
      "signed" -> if (txid != null && psbt != null) {
        Ok(SignTransactionsResult.Signed(txid = txid, psbt = sent.copy(base64 = psbt)))
      } else {
        Err(Error("A signed result is missing its txid or PSBT"))
      }
      "rejected" -> Ok(SignTransactionsResult.Rejected(code = error ?: "UNKNOWN"))
      "not_processed" -> Ok(SignTransactionsResult.NotProcessed)
      else -> Err(Error("Unknown sign-transactions status: $status"))
    }

  private fun PrivilegedActionInstance.toSigningError(): Error =
    when (privilegedActionType) {
      PrivilegedActionType.VERIFY_HARDWARE_SERIAL -> HardwareVerificationRequiredError(toPrimitive())
      else -> Error("Unexpected privileged action required: $privilegedActionType")
    }

  private suspend fun Error.isActiveKeysetChanged(): Boolean =
    this is HttpError.ClientError &&
      response.status == HttpStatusCode.Conflict &&
      ACTIVE_KEYSET_CHANGED in errorCodes(response)

  private fun Error.isClientError(vararg statuses: HttpStatusCode): Boolean =
    this is HttpError.ClientError && response.status in statuses

  private suspend fun errorCodes(response: HttpResponse): List<String> =
    response.bodyResult<ErrorCodesBody>().get()?.errors?.map { it.code }.orEmpty()

  @Serializable
  private data class SignTransactionsRequest(
    val psbts: List<String>,
  ) : RedactedRequestBody

  @Serializable(with = SignTransactionsResponseSerializer::class)
  private sealed interface SignTransactionsResponse : RedactedResponseBody {
    @Serializable
    data class Results(
      val results: List<TransactionResultBody>,
    ) : SignTransactionsResponse

    @Serializable
    data class Pending(
      @SerialName("privileged_action_instance")
      val privilegedActionInstance: PrivilegedActionInstance,
    ) : SignTransactionsResponse
  }

  /** One PSBT's result. [status] is `signed`, `rejected` or `not_processed`. */
  @Serializable
  private data class TransactionResultBody(
    val index: Int,
    val status: String,
    val txid: String? = null,
    val psbt: String? = null,
    val error: String? = null,
  )

  private object SignTransactionsResponseSerializer :
    JsonContentPolymorphicSerializer<SignTransactionsResponse>(SignTransactionsResponse::class) {
    override fun selectDeserializer(
      element: JsonElement,
    ): DeserializationStrategy<SignTransactionsResponse> {
      return when (element.jsonObject["privileged_action_instance"]) {
        null -> SignTransactionsResponse.Results.serializer()
        else -> SignTransactionsResponse.Pending.serializer()
      }
    }
  }

  /** The codes of an f8e error body, read as strings so an unknown code still parses. */
  @Serializable
  private data class ErrorCodesBody(
    val errors: List<ErrorCode>,
  ) {
    @Serializable
    data class ErrorCode(val code: String)
  }

  private companion object {
    const val ACTIVE_KEYSET_CHANGED = "ACTIVE_KEYSET_CHANGED"

    /** The batch route's code for a PSBT that pays or spends from a sanctioned address. */
    const val SANCTIONED_ADDRESS = "SANCTIONED_ADDRESS"

    /** How the single route answers a sanctions verdict. Ktor has no constant for it. */
    val UNAVAILABLE_FOR_LEGAL_REASONS = HttpStatusCode(451, "Unavailable For Legal Reasons")
  }

  @Serializable
  private data class SignTransactionRequest(
    val psbt: String,
    val grant: TxVerificationApproval? = null,
  ) : RedactedRequestBody

  @Serializable(with = SignTransactionResponseSerializer::class)
  private sealed interface SignTransactionResponse : RedactedResponseBody {
    @Serializable
    data class SignedResponse(
      @SerialName("tx")
      val signedPsbt: String? = null,
      val status: StatusCode? = null,
    ) : SignTransactionResponse

    @Serializable
    data class PrivilegedActionInstanceResponse(
      @SerialName("privileged_action_instance")
      val privilegedActionInstance: PrivilegedActionInstance,
    ) : SignTransactionResponse

    /**
     * Possible response status codes when starting a verification.
     *
     * This is used as a discriminator key for polymorphic response deserialization.
     */
    @JvmInline
    @Serializable
    value class StatusCode(val code: String) {
      companion object {
        val VERIFICATION_REQUIRED = StatusCode("VERIFICATION_REQUIRED")
        val SIGNED = StatusCode("SIGNED")
      }
    }
  }

  private object SignTransactionResponseSerializer :
    JsonContentPolymorphicSerializer<SignTransactionResponse>(SignTransactionResponse::class) {
    override fun selectDeserializer(
      element: JsonElement,
    ): DeserializationStrategy<SignTransactionResponse> {
      return when (element.jsonObject["privileged_action_instance"]) {
        null -> SignTransactionResponse.SignedResponse.serializer()
        else -> SignTransactionResponse.PrivilegedActionInstanceResponse.serializer()
      }
    }
  }
}
