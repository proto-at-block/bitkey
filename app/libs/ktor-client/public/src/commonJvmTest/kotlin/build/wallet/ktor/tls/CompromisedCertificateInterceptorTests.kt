package build.wallet.ktor.tls

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import okhttp3.Call
import okhttp3.CipherSuite
import okhttp3.Connection
import okhttp3.Handshake
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.TlsVersion
import okio.ByteString
import java.net.Socket
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLPeerUnverifiedException

class CompromisedCertificateInterceptorTests : FunSpec({
  test("reject cross-signs and alternate signatures before sending a request") {
    compromisedCertificateFixtures.forEach { certificate ->
      listOf(
        listOf(certificate),
        listOf(trustedRootFixture, certificate, trustedRootFixture),
        listOf(trustedRootFixture, certificate)
      ).forEach { certificates ->
        val chain = CertificateChain(certificates)
        shouldThrow<SSLPeerUnverifiedException> {
          CompromisedCertificateInterceptor.intercept(chain)
        }
        chain.requestSent.shouldBe(false)
      }
    }
  }

  test("allow an uncompromised root from the same advisory") {
    val chain = CertificateChain(listOf(trustedRootFixture))
    CompromisedCertificateInterceptor.intercept(chain)
    chain.requestSent.shouldBe(true)
  }

  test("reject HTTPS without a certificate chain") {
    val chain = CertificateChain(emptyList())
    shouldThrow<SSLPeerUnverifiedException> {
      CompromisedCertificateInterceptor.intercept(chain)
    }
    chain.requestSent.shouldBe(false)
  }

  test("preserve local HTTP support") {
    val chain = CertificateChain(emptyList(), "http://localhost/")
    CompromisedCertificateInterceptor.intercept(chain)
    chain.requestSent.shouldBe(true)
  }
})

private class CertificateChain(
  certificates: List<ByteString>,
  url: String = "https://example.com/",
) : Interceptor.Chain {
  var requestSent = false
    private set

  private val request = Request.Builder().url(url).build()
  private val handshake = Handshake.get(
    TlsVersion.TLS_1_3,
    CipherSuite.TLS_AES_128_GCM_SHA256,
    certificates.map { CertificateFactory.getInstance("X.509").generateCertificate(it.toByteArray().inputStream()) },
    emptyList()
  )

  override fun request(): Request = request

  override fun proceed(request: Request): Response {
    requestSent = true
    return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").build()
  }

  override fun connection(): Connection = object : Connection {
    override fun handshake(): Handshake = handshake

    override fun protocol(): Protocol = Protocol.HTTP_1_1

    override fun route(): Route = error("unused")

    override fun socket(): Socket = error("unused")
  }

  override fun call(): Call = error("unused")

  override fun connectTimeoutMillis(): Int = 0

  override fun readTimeoutMillis(): Int = 0

  override fun writeTimeoutMillis(): Int = 0

  override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

  override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this

  override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
}
