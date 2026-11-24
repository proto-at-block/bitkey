package build.wallet.feature.flags

import build.wallet.feature.FeatureFlagDaoFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class PartnerCountryFeatureFlagTests : FunSpec({
  test("defaults to disabled") {
    PartnerCountryFeatureFlag(FeatureFlagDaoFake()).defaultFlagValue.value.shouldBe(false)
  }
})
