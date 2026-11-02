package build.wallet.ktor.tls

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import okio.ByteString
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFRelease
import platform.Security.SecCertificateCreateWithData
import platform.Security.SecPolicyCreateBasicX509
import platform.Security.SecTrustCreateWithCertificates
import platform.Security.SecTrustRef
import platform.Security.SecTrustRefVar
import platform.Security.errSecSuccess

@OptIn(ExperimentalForeignApi::class)
class CompromisedCertificateTests : FunSpec({
  test("reject cross-signs and alternate signatures in the native trust chain") {
    compromisedCertificateFixtures.forEach { certificate ->
      certificate.withTrust { hasCompromisedCertificate(it).shouldBe(true) }
    }
  }

  test("allow an uncompromised root from the same advisory") {
    trustedRootFixture.withTrust { hasCompromisedCertificate(it).shouldBe(false) }
  }
})

@OptIn(ExperimentalForeignApi::class)
private fun ByteString.withTrust(block: (SecTrustRef) -> Unit) {
  val data = toByteArray().usePinned {
    CFDataCreate(null, it.addressOf(0).reinterpret(), size.convert())!!
  }
  try {
    val certificate = SecCertificateCreateWithData(null, data)!!
    try {
      val policy = SecPolicyCreateBasicX509()!!
      try {
        memScoped {
          val trust = alloc<SecTrustRefVar>()
          SecTrustCreateWithCertificates(certificate, policy, trust.ptr).shouldBe(errSecSuccess)
          val trustValue = trust.value!!
          try {
            block(trustValue)
          } finally {
            CFRelease(trustValue)
          }
        }
      } finally {
        CFRelease(policy)
      }
    } finally {
      CFRelease(certificate)
    }
  } finally {
    CFRelease(data)
  }
}
