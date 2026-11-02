package build.wallet.ktor.tls

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

/** Creates a platform HTTP client that rejects the compromised eMudhra CA public keys. */
expect fun createHttpClient(configure: HttpClientConfig<*>.() -> Unit = {}): HttpClient
