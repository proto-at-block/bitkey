package build.wallet.bdk.bindings

/**
 * An unspent output owned by a wallet.
 *
 * @property isCoinbase whether the output belongs to a coinbase transaction.
 * @property confirmationHeight height of the block that confirmed the output's transaction, or
 * null while it is unconfirmed. Legacy BDK wallets only report it for coinbase outputs.
 */
data class BdkUtxo(
  val outPoint: BdkOutPoint,
  val txOut: BdkTxOut,
  val isSpent: Boolean,
  val isCoinbase: Boolean,
  val confirmationHeight: Long?,
) {
  /**
   * Constructor for easier interop. Legacy BDK bindings don't report coinbase status or
   * confirmation height, so the wallet fills them in from its transactions.
   */
  constructor(
    outPoint: BdkOutPoint,
    txOut: BdkTxOut,
    isSpent: Boolean,
  ) : this(
    outPoint = outPoint,
    txOut = txOut,
    isSpent = isSpent,
    isCoinbase = false,
    confirmationHeight = null
  )

  /**
   * Whether this is a coinbase output that can't be spent yet at [chainTipHeight]. A coinbase
   * output needs [COINBASE_MATURITY] confirmations, and one that is unconfirmed has none.
   */
  fun isImmatureCoinbase(chainTipHeight: Long): Boolean {
    if (!isCoinbase) return false
    val height = confirmationHeight ?: return true
    val confirmations = chainTipHeight - height + 1
    return confirmations < COINBASE_MATURITY
  }

  companion object {
    /**
     * Confirmations a coinbase output needs before it can be spent.
     */
    const val COINBASE_MATURITY = 100
  }
}
