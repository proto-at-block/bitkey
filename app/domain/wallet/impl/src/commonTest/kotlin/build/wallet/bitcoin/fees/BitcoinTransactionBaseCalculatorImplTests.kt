package build.wallet.bitcoin.fees

import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.*
import build.wallet.money.BitcoinMoney
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.persistentMapOf

class BitcoinTransactionBaseCalculatorImplTests : FunSpec({
  val calculator = BitcoinTransactionBaseCalculatorImpl()
  val feeMap =
    persistentMapOf(
      FASTEST to Fee(BitcoinMoney.sats(1000)),
      THIRTY_MINUTES to Fee(BitcoinMoney.sats(300)),
      SIXTY_MINUTES to Fee(BitcoinMoney.sats(150))
    )

  context("Exact Amount") {
    test("minimum is send amount + fees[SIXTY_MINUTES]") {
      val amountToSend = BitcoinMoney.sats(50_000)
      calculator.minimumSatsRequiredForTransaction(
        spendableAmount = BitcoinBalanceFake.total,
        sendAmount = ExactAmount(amountToSend),
        fees = feeMap
      ).shouldBe(
        amountToSend + feeMap.getValue(SIXTY_MINUTES).amount
      )
    }
  }

  context("Send All") {
    test("minimum is balance - fees[FASTEST]") {
      calculator.minimumSatsRequiredForTransaction(
        spendableAmount = BitcoinBalanceFake.total,
        sendAmount = SendAll,
        fees = feeMap
      ).shouldBe(
        BitcoinBalanceFake.total - feeMap.getValue(FASTEST).amount
      )
    }

    test("minimum uses the highest available fee when faster priorities are missing") {
      val selectedTotal = BitcoinMoney.sats(20_000)
      calculator.minimumSatsRequiredForTransaction(
        spendableAmount = selectedTotal,
        sendAmount = SendAll,
        fees = persistentMapOf(SIXTY_MINUTES to feeMap.getValue(SIXTY_MINUTES))
      ).shouldBe(
        selectedTotal - feeMap.getValue(SIXTY_MINUTES).amount
      )
    }

    test("minimum stays positive when a slower fee is more than the funds") {
      calculator.minimumSatsRequiredForTransaction(
        spendableAmount = BitcoinMoney.sats(10_000),
        sendAmount = SendAll,
        fees = persistentMapOf(
          FASTEST to Fee(BitcoinMoney.sats(200)),
          THIRTY_MINUTES to Fee(BitcoinMoney.sats(20_000))
        )
      ).shouldBe(BitcoinMoney.sats(9_800))
    }

    test("minimum is negative when every fee would leave a dust output") {
      calculator.minimumSatsRequiredForTransaction(
        spendableAmount = BitcoinMoney.sats(1_000),
        sendAmount = SendAll,
        fees = persistentMapOf(
          FASTEST to Fee(BitcoinMoney.sats(900)),
          SIXTY_MINUTES to Fee(BitcoinMoney.sats(800))
        )
      ).isNegative.shouldBe(true)
    }
  }
})
