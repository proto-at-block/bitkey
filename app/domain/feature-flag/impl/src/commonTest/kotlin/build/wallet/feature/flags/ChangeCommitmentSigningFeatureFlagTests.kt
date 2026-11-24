package build.wallet.feature.flags

import build.wallet.feature.FeatureFlagDaoFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ChangeCommitmentSigningFeatureFlagTests : FunSpec({
  test("proof signing stays disabled until explicitly rolled out") {
    val flag = ChangeCommitmentSigningFeatureFlag(FeatureFlagDaoFake())
    flag.defaultFlagValue.value shouldBe false
  }
})
