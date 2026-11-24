package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue

/**
 * Feature flag for the Appearance toggles that hide Buy and Sell on the Home screen.
 *
 * While off, the toggles aren't shown and Home shows Buy and Sell as usual, whatever was saved
 * for them.
 */
class HideHomeActionsFeatureFlag(
  featureFlagDao: FeatureFlagDao,
) : FeatureFlag<FeatureFlagValue.BooleanFlag>(
    identifier = "mobile-hide-home-actions-enabled",
    title = "Hide Home Buy and Sell",
    description = "Show Appearance toggles that hide Buy and Sell on the Home screen.",
    defaultFlagValue = FeatureFlagValue.BooleanFlag(false),
    featureFlagDao = featureFlagDao,
    type = FeatureFlagValue.BooleanFlag::class
  )
