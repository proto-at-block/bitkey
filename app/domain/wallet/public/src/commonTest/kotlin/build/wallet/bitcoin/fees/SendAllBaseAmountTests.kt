package build.wallet.bitcoin.fees

import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.*
import build.wallet.money.BitcoinMoney
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class SendAllBaseAmountTests : FunSpec({
  val spendableAmount = BitcoinMoney.sats(100_000)

  test("subtracts the highest fee") {
    sendAllBaseAmount(
      spendableAmount = spendableAmount,
      fees = mapOf(
        FASTEST to Fee(BitcoinMoney.sats(3_000)),
        THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
        SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
      )
    ).shouldBe(BitcoinMoney.sats(97_000))
  }

  test("subtracts the highest available fee when faster priorities are missing") {
    sendAllBaseAmount(
      spendableAmount = spendableAmount,
      fees = mapOf(
        THIRTY_MINUTES to Fee(BitcoinMoney.sats(2_000)),
        SIXTY_MINUTES to Fee(BitcoinMoney.sats(1_000))
      )
    ).shouldBe(BitcoinMoney.sats(98_000))
  }

  test("skips a fee the spendable amount can't fund") {
    sendAllBaseAmount(
      spendableAmount = BitcoinMoney.sats(10_000),
      fees = mapOf(
        FASTEST to Fee(BitcoinMoney.sats(200)),
        THIRTY_MINUTES to Fee(BitcoinMoney.sats(20_000)),
        SIXTY_MINUTES to Fee(BitcoinMoney.sats(100))
      )
    ).shouldBe(BitcoinMoney.sats(9_800))
  }

  test("skips a fee that would leave a dust output") {
    sendAllBaseAmount(
      spendableAmount = BitcoinMoney.sats(10_000),
      fees = mapOf(
        FASTEST to Fee(BitcoinMoney.sats(200)),
        THIRTY_MINUTES to Fee(BitcoinMoney.sats(9_999)),
        SIXTY_MINUTES to Fee(BitcoinMoney.sats(200))
      )
    ).shouldBe(BitcoinMoney.sats(9_800))
  }

  test("keeps a fee that leaves exactly the native SegWit dust limit") {
    sendAllBaseAmount(
      spendableAmount = BitcoinMoney.sats(10_000),
      fees = mapOf(
        FASTEST to Fee(BitcoinMoney.sats(200)),
        THIRTY_MINUTES to Fee(BitcoinMoney.sats(9_706))
      )
    ).shouldBe(BitcoinMoney.sats(294))
  }

  test("keeps a fee that leaves a native SegWit output below the legacy dust limit") {
    sendAllBaseAmount(
      spendableAmount = BitcoinMoney.sats(1_000),
      fees = mapOf(
        FASTEST to Fee(BitcoinMoney.sats(600)),
        THIRTY_MINUTES to Fee(BitcoinMoney.sats(400)),
        SIXTY_MINUTES to Fee(BitcoinMoney.sats(200))
      )
    ).shouldBe(BitcoinMoney.sats(400))
  }

  test("is negative when every fee would leave a dust output") {
    sendAllBaseAmount(
      spendableAmount = BitcoinMoney.sats(1_000),
      fees = mapOf(
        FASTEST to Fee(BitcoinMoney.sats(900)),
        SIXTY_MINUTES to Fee(BitcoinMoney.sats(800))
      )
    ).shouldBe(BitcoinMoney.sats(-94))
  }

  test("is negative when the spendable amount can't fund any fee") {
    sendAllBaseAmount(
      spendableAmount = BitcoinMoney.sats(1_000),
      fees = mapOf(
        THIRTY_MINUTES to Fee(BitcoinMoney.sats(3_000)),
        SIXTY_MINUTES to Fee(BitcoinMoney.sats(2_000))
      )
    ).shouldBe(BitcoinMoney.sats(-1_294))
  }

  test("is the spendable amount without fees") {
    sendAllBaseAmount(spendableAmount = spendableAmount, fees = emptyMap())
      .shouldBe(spendableAmount)
  }
})
