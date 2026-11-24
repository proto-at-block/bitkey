package build.wallet.bitcoin.balance

import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bdk.bindings.BdkScriptMock
import build.wallet.bdk.bindings.BdkTxOut
import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.money.BitcoinMoney
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class UnfrozenBalanceTests : FunSpec({
  fun utxo(
    txid: String,
    value: ULong,
  ) = BdkUtxo(
    outPoint = BdkOutPoint(txid, 0u),
    txOut = BdkTxOut(value = value, scriptPubkey = BdkScriptMock()),
    isSpent = false
  )

  val confirmed = utxo("confirmed", 60_000u)
  val frozenConfirmed = utxo("frozen-confirmed", 25_000u)
  val pending = utxo("pending", 10_000u)
  val frozenPending = utxo("frozen-pending", 5_000u)

  val transactionsData = TransactionsDataMock.copy(
    balance = BitcoinBalanceFake(
      confirmed = BitcoinMoney.sats(85_000),
      untrustedPending = BitcoinMoney.sats(15_000)
    ),
    utxos = Utxos(
      confirmed = setOf(confirmed, frozenConfirmed),
      unconfirmed = setOf(pending, frozenPending)
    )
  )

  test("unfrozen balance is the total balance when no coins are frozen") {
    transactionsData.unfrozenBalance(emptySet()).shouldBe(
      UnfrozenBalance(total = BitcoinMoney.sats(100_000), frozen = BitcoinMoney.zero())
    )
  }

  test("unfrozen balance leaves out frozen coins whether confirmed or pending") {
    transactionsData.unfrozenBalance(setOf(frozenConfirmed.outPoint, frozenPending.outPoint))
      .shouldBe(
        UnfrozenBalance(total = BitcoinMoney.sats(70_000), frozen = BitcoinMoney.sats(30_000))
      )
  }

  test("unfrozen balance ignores frozen outpoints the wallet no longer holds") {
    transactionsData.unfrozenBalance(setOf(BdkOutPoint("spent", 1u), frozenPending.outPoint))
      .shouldBe(
        UnfrozenBalance(total = BitcoinMoney.sats(95_000), frozen = BitcoinMoney.sats(5_000))
      )
  }

  test("unfrozen balance is zero when every coin is frozen") {
    val allFrozen = transactionsData.utxos.all.map { it.outPoint }.toSet()

    transactionsData.unfrozenBalance(allFrozen).shouldBe(
      UnfrozenBalance(total = BitcoinMoney.zero(), frozen = BitcoinMoney.sats(100_000))
    )
  }
})
