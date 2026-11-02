package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue

/**
 * When enabled, the wallet checks a Speed Up replacement with the
 * [build.wallet.bitcoin.wallet.FeeBumpVerifier] before signing it, and refuses to sign one for a
 * transaction the wallet didn't sign.
 */
class SpeedUpVerificationFeatureFlag(
  featureFlagDao: FeatureFlagDao,
) : FeatureFlag<FeatureFlagValue.BooleanFlag>(
    identifier = "mobile-speed-up-verification-enabled",
    title = "Speed Up Verification",
    description = "Verifies that the wallet signed the transaction it speeds up before signing the replacement",
    defaultFlagValue = FeatureFlagValue.BooleanFlag(true),
    featureFlagDao = featureFlagDao,
    type = FeatureFlagValue.BooleanFlag::class
  )
