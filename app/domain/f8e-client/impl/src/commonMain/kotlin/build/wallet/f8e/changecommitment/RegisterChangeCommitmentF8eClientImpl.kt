package build.wallet.f8e.changecommitment

import build.wallet.bitkey.app.AppGlobalAuthKey
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.crypto.PublicKey
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.f8e.F8eEnvironment
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.f8e.client.F8eHttpClient
import build.wallet.f8e.client.plugins.applyTo
import build.wallet.f8e.client.plugins.withAccountId
import build.wallet.f8e.client.plugins.withAppAuthKey
import build.wallet.f8e.client.plugins.withEnvironment
import build.wallet.ktor.result.NetworkingError
import build.wallet.ktor.result.bodyResult
import build.wallet.ktor.result.setRedactedBody
import com.github.michaelbull.result.Result
import io.ktor.client.plugins.retry
import io.ktor.client.request.post

@BitkeyInject(AppScope::class)
class RegisterChangeCommitmentF8eClientImpl(
  private val f8eHttpClient: F8eHttpClient,
) : RegisterChangeCommitmentF8eClient {
  override suspend fun register(
    f8eEnvironment: F8eEnvironment,
    fullAccountId: FullAccountId,
    keysetId: String,
    appAuthKey: PublicKey<AppGlobalAuthKey>,
    proof: PrivilegedActionProof,
    commitment: RegisterChangeCommitmentRequest,
  ): Result<RegisterChangeCommitmentResponse, NetworkingError> =
    f8eHttpClient.authenticated().bodyResult {
      post("/api/accounts/${fullAccountId.serverId}/keysets/$keysetId/change-commitment") {
        // W1 replacement has no replay receipt. A lost response must be reconciled with GET,
        // never automatically replayed after another installation may have replaced the root.
        retry { noRetry() }
        withEnvironment(f8eEnvironment)
        withAccountId(fullAccountId)
        withAppAuthKey(appAuthKey)
        proof.applyTo(this)
        setRedactedBody(commitment)
      }
    }
}
