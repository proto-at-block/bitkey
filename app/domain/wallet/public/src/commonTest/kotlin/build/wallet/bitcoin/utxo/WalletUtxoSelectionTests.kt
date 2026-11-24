package build.wallet.bitcoin.utxo

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.utxo.UtxoSelectionConfirmationStatus.Confirmed
import build.wallet.bitcoin.utxo.UtxoSelectionConfirmationStatus.Unconfirmed
import build.wallet.money.BitcoinMoney.Companion.sats
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly

class WalletUtxoSelectionTests : FunSpec({
  test("wallet utxos convert to selectable utxos with confirmation and freeze state") {
    val confirmed = walletUtxo(id = "confirmed", sats = 100, isFrozen = false)
    val frozen = walletUtxo(id = "frozen", sats = 200, isFrozen = true)
    val unconfirmed = walletUtxo(id = "unconfirmed", sats = 300, isFrozen = false)

    WalletUtxos(
      confirmed = listOf(confirmed, frozen),
      unconfirmed = listOf(unconfirmed)
    ).toSelectableUtxos(chainTipHeight = 1_000).shouldContainExactly(
      SelectableUtxo(
        outPoint = confirmed.utxo.outPoint,
        amount = sats(100),
        confirmationStatus = Confirmed,
        isSpent = false,
        isFrozen = false
      ),
      SelectableUtxo(
        outPoint = frozen.utxo.outPoint,
        amount = sats(200),
        confirmationStatus = Confirmed,
        isSpent = false,
        isFrozen = true
      ),
      SelectableUtxo(
        outPoint = unconfirmed.utxo.outPoint,
        amount = sats(300),
        confirmationStatus = Unconfirmed,
        isSpent = false,
        isFrozen = false
      )
    )
  }
})

private fun walletUtxo(
  id: String,
  sats: Long,
  isFrozen: Boolean,
) = WalletUtxo(
  utxo = BdkUtxo(
    outPoint = BdkOutPoint(txid = id, vout = 0u),
    txOut = BdkTxOut(value = sats.toULong(), scriptPubkey = BdkScriptMock()),
    isSpent = false
  ),
  sourceTransaction = null,
  labels = emptySet(),
  isFrozen = isFrozen
)
