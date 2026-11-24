package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue.StringFlag

/**
 * Flag choosing how a coin's detail screen locks and unlocks the coin, as one of
 * [CoinSlideToLock]'s values. Any other value is [CoinSlideToLock.Off].
 *
 * This is an experiment. Defaults to off on all builds.
 */
class CoinSlideToLockFeatureFlag(
  featureFlagDao: FeatureFlagDao,
) : FeatureFlag<StringFlag>(
    identifier = "mobile-coin-slide-to-lock",
    title = "Coin Slide to Lock",
    description = "How a coin's detail screen locks it: off for the lock switch and Done, " +
      "slider for a slide to lock, or slider-and-padlock for a slide to lock that builds a " +
      "fullscreen padlock",
    defaultFlagValue = StringFlag(CoinSlideToLock.Off.flagValue),
    featureFlagDao = featureFlagDao,
    type = StringFlag::class
  )

/**
 * How a coin's detail screen locks and unlocks the coin, set by [CoinSlideToLockFeatureFlag].
 *
 * @property flagValue the flag's value for it.
 */
enum class CoinSlideToLock(val flagValue: String) {
  /** A lock switch, and a Done button that leaves the screen. */
  Off("off"),

  /** A slide to lock in place of the switch and Done. */
  Slider("slider"),

  /** A slide to lock that builds a fullscreen dots padlock as it slides. */
  SliderAndPadlock("slider-and-padlock"),
  ;

  companion object {
    /** The choice [flagValue] names, ignoring case and spaces around it, or [Off] if none. */
    fun from(flagValue: String): CoinSlideToLock {
      val name = flagValue.trim().lowercase()
      return entries.firstOrNull { it.flagValue == name } ?: Off
    }
  }
}
