package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue.BooleanFlag

/**
 * Flag determining whether sweeps are generated as one transaction per coin (UTXO) instead of one
 * transaction per source keyset.
 *
 * Exists to exercise W3 batch sweep signing, where the hardware signs many 1-input/1-output sweep
 * transactions on a single approval. Coins that can't cover their own fee, and coinbase outputs
 * that haven't matured, are skipped.
 *
 * Defaults to false on all builds.
 */
class SweepPerCoinFeatureFlag(
  featureFlagDao: FeatureFlagDao,
) : FeatureFlag<BooleanFlag>(
    identifier = "mobile-sweep-per-coin-enabled",
    title = "Sweep one coin per transaction",
    description = "Generate recovery and upgrade sweeps as one transaction per coin, for testing " +
      "W3 batch sweep signing",
    defaultFlagValue = BooleanFlag(false),
    featureFlagDao = featureFlagDao,
    type = BooleanFlag::class
  )
