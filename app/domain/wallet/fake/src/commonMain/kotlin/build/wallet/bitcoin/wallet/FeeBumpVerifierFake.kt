package build.wallet.bitcoin.wallet

class FeeBumpVerifierFake : FeeBumpVerifier {
  var verification: FeeBumpVerification = FeeBumpVerification.Approved
  val requests = mutableListOf<FeeBumpVerificationRequest>()

  override fun verify(request: FeeBumpVerificationRequest): FeeBumpVerification {
    requests += request
    return verification
  }

  fun reset() {
    verification = FeeBumpVerification.Approved
    requests.clear()
  }
}
