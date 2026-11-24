package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue

class ChangeCommitmentWindowSizeFeatureFlag(featureFlagDao: FeatureFlagDao) : FeatureFlag<FeatureFlagValue.DoubleFlag>(
  identifier = "mobile-change-commitment-window-size",
  title = "Change commitment initial window",
  description = "Window size for future registrations; zero disables new registrations.",
  defaultFlagValue = FeatureFlagValue.DoubleFlag(0.0),
  featureFlagDao = featureFlagDao,
  type = FeatureFlagValue.DoubleFlag::class
)
