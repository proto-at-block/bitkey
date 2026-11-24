package build.wallet.bitcoin.transactions

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.money.BitcoinMoney
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class TransactionsDataTests : FunSpec({
  val confirmedUtxo = utxo(txid = "confirmed", sats = 30_000u)
  val otherConfirmedUtxo = utxo(txid = "other-confirmed", sats = 50_000u)
  val unconfirmedUtxo = utxo(txid = "unconfirmed", sats = 20_000u)

  val transactionsData = TransactionsDataMock.copy(
    balance = BitcoinBalanceFake(confirmed = BitcoinMoney.sats(1_000_000)),
    utxos = Utxos(
      confirmed = setOf(confirmedUtxo, otherConfirmedUtxo),
      unconfirmed = setOf(unconfirmedUtxo)
    )
  )

  test("spendable amount is the wallet balance without a selection") {
    transactionsData.spendableAmount(emptySet())
      .shouldBe(BitcoinMoney.sats(1_000_000))
  }

  test("spendable amount is the selected UTXOs' total with a selection") {
    transactionsData.spendableAmount(setOf(confirmedUtxo.outPoint, unconfirmedUtxo.outPoint))
      .shouldBe(BitcoinMoney.sats(50_000))
  }

  test("spendable amount ignores selected outpoints that are no longer in the wallet") {
    transactionsData.spendableAmount(setOf(confirmedUtxo.outPoint, BdkOutPoint("gone", 0u)))
      .shouldBe(BitcoinMoney.sats(30_000))
  }
})

private fun utxo(
  txid: String,
  sats: ULong,
) = BdkUtxo(
  outPoint = BdkOutPoint(txid, 0u),
  txOut = BdkTxOut(value = sats, scriptPubkey = BdkScriptMock()),
  isSpent = false
)
