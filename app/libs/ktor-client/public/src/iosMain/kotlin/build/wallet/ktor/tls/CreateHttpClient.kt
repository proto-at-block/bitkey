package build.wallet.ktor.tls

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.darwin.Darwin
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readBytes
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.serverTrust
import platform.Security.SecCertificateCopyKey
import platform.Security.SecKeyCopyExternalRepresentation
import platform.Security.SecTrustEvaluateWithError
import platform.Security.SecTrustGetCertificateAtIndex
import platform.Security.SecTrustGetCertificateCount
import platform.Security.SecTrustRef

@OptIn(ExperimentalForeignApi::class)
actual fun createHttpClient(configure: HttpClientConfig<*>.() -> Unit): HttpClient =
  HttpClient(Darwin) {
    configure()
    engine {
      handleChallenge { _, _, challenge, completionHandler ->
        val protectionSpace = challenge.protectionSpace
        val reject = if (protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust) {
          val trust = protectionSpace.serverTrust
          trust == null || !SecTrustEvaluateWithError(trust, null) || hasCompromisedCertificate(trust)
        } else {
          false
        }
        completionHandler(
          if (reject) {
            NSURLSessionAuthChallengeCancelAuthenticationChallenge
          } else {
            // Keep URLSession's default trust, hostname, and ATS checks.
            NSURLSessionAuthChallengePerformDefaultHandling
          },
          null
        )
      }
    }
  }

@OptIn(ExperimentalForeignApi::class)
internal fun hasCompromisedCertificate(trust: SecTrustRef): Boolean {
  val count = SecTrustGetCertificateCount(trust)
  if (count == 0L) return true
  return (0 until count).any { index ->
    val certificate = SecTrustGetCertificateAtIndex(trust, index) ?: return@any true
    val key = SecCertificateCopyKey(certificate) ?: return@any true
    try {
      val data = SecKeyCopyExternalRepresentation(key, null) ?: return@any true
      try {
        val bytes = CFDataGetBytePtr(data) ?: return@any true
        val publicKey = bytes.readBytes(CFDataGetLength(data).toInt())
        // All eight compromised keys are P-384. Security exports EC keys as X9.63 points;
        // prepend the P-384 SubjectPublicKeyInfo header to match the advisory's SPKI hashes.
        publicKey.size == 97 && publicKey[0] == 0x04.toByte() &&
          isCompromisedPublicKey((p384SubjectPublicKeyInfoHeader + publicKey).toByteString())
      } finally {
        CFRelease(data)
      }
    } finally {
      CFRelease(key)
    }
  }
}

private val p384SubjectPublicKeyInfoHeader =
  "3076301006072a8648ce3d020106052b81040022036200".decodeHex().toByteArray()
