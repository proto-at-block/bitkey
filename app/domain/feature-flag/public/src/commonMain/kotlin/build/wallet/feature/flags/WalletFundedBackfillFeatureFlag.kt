package build.wallet.feature.flags

import build.wallet.feature.FeatureFlag
import build.wallet.feature.FeatureFlagDao
import build.wallet.feature.FeatureFlagValue.BooleanFlag

/**
 * Flag determining whether the app re-sends a lost `ACTION_APP_WALLET_FUNDED` analytics event.
 * See `WalletFundedBackfillWorker`.
 *
 * Defaults to false on all builds.
 */
class WalletFundedBackfillFeatureFlag(
  featureFlagDao: FeatureFlagDao,
) : FeatureFlag<BooleanFlag>(
    identifier = "mobile-wallet-funded-backfill-enabled",
    title = "Wallet Funded Backfill",
    description = "Re-sends the wallet funded analytics event lost between Jul 13 and Aug 13 2026",
    defaultFlagValue = BooleanFlag(false),
    featureFlagDao = featureFlagDao,
    type = BooleanFlag::class
  )
