package build.wallet.recovery.sweep.history

import build.wallet.worker.AppWorker

/**
 * Rebuilds [RecoveryTransaction]s from the chain for recoveries the device has no record of,
 * such as one finished before a reinstall or a restore from cloud backup. A recovery transaction
 * is one an inactive keyset sent and another of the account's keysets received.
 *
 * Runs while the per-coin sweep flag is on.
 */
interface RecoveryTransactionBackfillWorker : AppWorker
