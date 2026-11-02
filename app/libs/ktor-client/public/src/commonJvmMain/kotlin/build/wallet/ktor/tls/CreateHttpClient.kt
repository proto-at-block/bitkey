package build.wallet.ktor.tls

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Interceptor
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import javax.net.ssl.SSLPeerUnverifiedException

actual fun createHttpClient(configure: HttpClientConfig<*>.() -> Unit): HttpClient =
  HttpClient(OkHttp) {
    configure()
    engine {
      addNetworkInterceptor(CompromisedCertificateInterceptor)
    }
  }

internal object CompromisedCertificateInterceptor : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    // OkHttp has already validated trust and hostname. Check its cleaned chain before sending HTTP data.
    val certificates = chain.connection()?.handshake()?.peerCertificates.orEmpty()
    if (chain.request().url.isHttps && certificates.isEmpty()) {
      throw SSLPeerUnverifiedException("Missing TLS certificate chain")
    }
    if (certificates.any { isCompromisedPublicKey(it.publicKey.encoded.toByteString()) }) {
      throw SSLPeerUnverifiedException("Compromised eMudhra CA certificate")
    }
    return chain.proceed(chain.request())
  }
}
