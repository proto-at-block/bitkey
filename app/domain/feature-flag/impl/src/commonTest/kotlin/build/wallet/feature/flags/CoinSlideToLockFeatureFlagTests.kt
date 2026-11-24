package build.wallet.feature.flags

import build.wallet.feature.FeatureFlagDaoFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CoinSlideToLockFeatureFlagTests : FunSpec({
  val featureFlagDao = FeatureFlagDaoFake()

  beforeTest {
    featureFlagDao.reset()
  }

  test("defaults to off") {
    val flag = CoinSlideToLockFeatureFlag(featureFlagDao)
    CoinSlideToLock.from(flag.defaultFlagValue.value).shouldBe(CoinSlideToLock.Off)
  }

  test("reads each choice from its value") {
    CoinSlideToLock.from("off").shouldBe(CoinSlideToLock.Off)
    CoinSlideToLock.from("slider").shouldBe(CoinSlideToLock.Slider)
    CoinSlideToLock.from("slider-and-padlock").shouldBe(CoinSlideToLock.SliderAndPadlock)
  }

  test("ignores case and spaces around the value") {
    CoinSlideToLock.from(" Slider-And-Padlock ").shouldBe(CoinSlideToLock.SliderAndPadlock)
  }

  test("reads anything else as off") {
    CoinSlideToLock.from("").shouldBe(CoinSlideToLock.Off)
    CoinSlideToLock.from("true").shouldBe(CoinSlideToLock.Off)
  }
})
