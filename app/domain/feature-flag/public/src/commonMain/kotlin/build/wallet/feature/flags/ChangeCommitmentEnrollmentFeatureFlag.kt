package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue

class ChangeCommitmentEnrollmentFeatureFlag(featureFlagDao: FeatureFlagDao) : FeatureFlag<FeatureFlagValue.BooleanFlag>(
  identifier = "mobile-change-commitment-enrollment",
  title = "Change commitment enrollment",
  description = "Enroll private keysets before enabling Mobile Pay.",
  defaultFlagValue = FeatureFlagValue.BooleanFlag(false),
  featureFlagDao = featureFlagDao,
  type = FeatureFlagValue.BooleanFlag::class
)
