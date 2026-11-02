package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue

/**
 * Lets customers speed up a pending transaction by replacing it with a higher fee (RBF), with
 * either BDK version.
 */
class SpeedUpTransactionFeatureFlag(
  featureFlagDao: FeatureFlagDao,
) : FeatureFlag<FeatureFlagValue.BooleanFlag>(
    identifier = "mobile-speed-up-transaction-enabled",
    title = "Speed Up Transactions",
    description = "Lets customers speed up pending transactions with a fee bump (RBF).",
    defaultFlagValue = FeatureFlagValue.BooleanFlag(false),
    featureFlagDao = featureFlagDao,
    type = FeatureFlagValue.BooleanFlag::class
  )
