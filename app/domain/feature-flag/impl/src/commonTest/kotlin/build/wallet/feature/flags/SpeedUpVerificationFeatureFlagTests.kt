package build.wallet.feature.flags

import build.wallet.feature.FeatureFlagDaoFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class SpeedUpVerificationFeatureFlagTests : FunSpec({
  val featureFlagDao = FeatureFlagDaoFake()

  beforeTest {
    featureFlagDao.reset()
  }

  test("defaults to true") {
    val flag = SpeedUpVerificationFeatureFlag(featureFlagDao)
    flag.defaultFlagValue.value.shouldBe(true)
  }
})
