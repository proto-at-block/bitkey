package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue

/**
 * Allows customers to configure a custom Electrum server from the logged-out
 * onboarding "More options" screen, before creating or restoring a wallet.
 */
class LoggedOutCustomElectrumServerFeatureFlag(
  featureFlagDao: FeatureFlagDao,
) : FeatureFlag<FeatureFlagValue.BooleanFlag>(
    identifier = "mobile-logged-out-custom-electrum-server",
    title = "Logged Out Custom Electrum Server",
    description = "Enables configuring a custom Electrum server before creating or restoring a wallet",
    defaultFlagValue = FeatureFlagValue.BooleanFlag(false),
    featureFlagDao = featureFlagDao,
    type = FeatureFlagValue.BooleanFlag::class
  )
