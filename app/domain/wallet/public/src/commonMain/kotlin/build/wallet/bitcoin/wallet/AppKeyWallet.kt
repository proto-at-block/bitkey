package build.wallet.bitcoin.wallet

/**
 * A native-SegWit wallet controlled only by an app spending key.
 *
 * A full scan is explicit because ordinary incremental synchronization only checks previously
 * revealed scripts and can miss externally derived addresses.
 */
interface AppKeyWallet : SpendingWallet
