package build.wallet.bitcoin.transactions

import build.wallet.worker.AppWorker

/**
 * Re-sends `ACTION_APP_WALLET_FUNDED` for wallets first funded between Jul 13 and Aug 13 2026 UTC,
 * when analytics events are missing. The original event fired for those customers but never
 * reached analytics, and the app won't send it again on its own. The re-sent event's time is when
 * the wallet's earliest incoming transaction confirmed.
 *
 * Checks once per full account. Gated by `WalletFundedBackfillFeatureFlag`; remove both once the
 * backfill is complete.
 */
interface WalletFundedBackfillWorker : AppWorker
