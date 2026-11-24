package build.wallet.bitcoin.wallet

import build.wallet.bitkey.spending.SpendingKeyset

/**
 * Identifier of this keyset's watch-only wallet, which also names its database.
 *
 * Based on the f8e keyset ID rather than [SpendingKeyset.localId]: keysets rebuilt from f8e get a
 * new random localId on every fetch, which would open a new, empty database each time. It also
 * never matches the keyset's spending wallet, whose identifier is its localId.
 */
val SpendingKeyset.watchingWalletIdentifier: String
  get() = "WatchingWallet ${f8eSpendingKeyset.keysetId}"
