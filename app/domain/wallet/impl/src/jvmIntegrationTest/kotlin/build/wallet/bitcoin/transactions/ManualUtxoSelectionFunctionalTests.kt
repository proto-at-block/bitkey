package build.wallet.bitcoin.transactions

import build.wallet.bdk.bindings.BdkUtxo
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator.FeeEstimationError
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.SendAll
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.SIXTY_MINUTES
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.THIRTY_MINUTES
import build.wallet.money.BitcoinMoney.Companion.sats
import build.wallet.testing.AppTester
import build.wallet.testing.ext.addSomeFunds
import build.wallet.testing.ext.getActiveFullAccount
import build.wallet.testing.ext.getActiveWallet
import build.wallet.testing.ext.onboardFullAccountWithFakeHardware
import build.wallet.testing.ext.returnFundsToTreasury
import build.wallet.testing.ext.signPsbtWithHardware
import build.wallet.testing.ext.testForBdk1AndBdk2
import build.wallet.testing.ext.waitForFunds
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlin.math.abs

/**
 * Verifies manual UTXO selection end to end on regtest, on both the legacy and BDK2 wallets:
 * the PSBTs built for a send spend only the selected UTXO, and the fee estimate for that
 * selection matches the fees on those PSBTs.
 */
class ManualUtxoSelectionFunctionalTests : FunSpec({

  /**
   * The fee estimator approximates the signed witness size, so it can be a few vbytes off the
   * fee BDK computes. One extra 2-of-3 P2WSH input adds roughly 105 vbytes, so this tolerance
   * still fails if the estimate was built from a different number of inputs.
   */
  val feeToleranceVbytes = 5L

  suspend fun AppTester.fundTwoUtxos(): List<BdkUtxo> {
    addSomeFunds(amount = sats(20_000L))
    addSomeFunds(amount = sats(30_000L))
    waitForFunds { it.confirmed == sats(50_000L) }

    return getActiveWallet().unspentOutputs().first().also { it.shouldHaveSize(2) }
  }

  testForBdk1AndBdk2(
    "exact amount spends only the selected UTXO and fee estimate matches the PSBTs",
    isIsolatedTest = true
  ) { app ->
    app.onboardFullAccountWithFakeHardware()

    val selectedUtxo = app.fundTwoUtxos().minBy { it.txOut.value }
    val selectedOutPoints = setOf(selectedUtxo.outPoint)
    val sendAmount = ExactAmount(sats(5_000L))
    val recipientAddress = app.treasuryWallet.getReturnAddress()

    val psbts = app.bitcoinWalletService.createPsbtsForSendAmount(
      sendAmount = sendAmount,
      recipientAddress = recipientAddress,
      selectedOutPoints = selectedOutPoints
    ).shouldBeOk()

    val psbtsByPriority = mapOf(
      FASTEST to psbts.fastest.shouldNotBeNull(),
      THIRTY_MINUTES to psbts.thirtyMinutes.shouldNotBeNull(),
      SIXTY_MINUTES to psbts.sixtyMinutes
    )
    psbtsByPriority.values.forEach { psbt ->
      psbt.inputs.map { it.outpoint }.toSet().shouldBe(selectedOutPoints)
    }

    val estimatedFees = app.bitcoinTransactionFeeEstimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = app.getActiveFullAccount(),
      recipientAddress = recipientAddress,
      amount = sendAmount,
      selectedOutPoints = selectedOutPoints
    ).shouldBeOk()

    psbtsByPriority.forEach { (priority, psbt) ->
      val actualFeeSats = psbt.fee.amount.fractionalUnitValue.longValue()
      val estimatedFeeSats = estimatedFees.getValue(priority).amount.fractionalUnitValue.longValue()
      val feeRateSatsPerVbyte = actualFeeSats.toDouble() / psbt.vsize
      val toleranceSats = (feeRateSatsPerVbyte * feeToleranceVbytes).toLong() + 1

      abs(actualFeeSats - estimatedFeeSats).shouldBeLessThanOrEqual(toleranceSats)
    }

    app.returnFundsToTreasury()
  }

  testForBdk1AndBdk2(
    "a send with selected UTXOs broadcasts a transaction spending exactly them",
    isIsolatedTest = true
  ) { app ->
    app.onboardFullAccountWithFakeHardware()

    val utxos = app.fundTwoUtxos()
    val selectedUtxo = utxos.minBy { it.txOut.value }
    val otherUtxo = utxos.maxBy { it.txOut.value }
    val selectedOutPoints = setOf(selectedUtxo.outPoint)

    // Builds the PSBTs the way the send flow does once the customer chooses coins.
    val psbts = app.bitcoinWalletService.createPsbtsForSendAmount(
      sendAmount = ExactAmount(sats(5_000L)),
      recipientAddress = app.treasuryWallet.getReturnAddress(),
      selectedOutPoints = selectedOutPoints
    ).shouldBeOk()
    val appSignedPsbt = psbts.sixtyMinutes

    val signedPsbt = app.signPsbtWithHardware(appSignedPsbt)
    app.bitcoinWalletService.broadcast(signedPsbt, SIXTY_MINUTES).shouldBeOk()

    val wallet = app.getActiveWallet()
    wallet.sync().shouldBeOk()
    val broadcastTransaction = wallet.transactions()
      .first { transactions -> transactions.any { it.id == signedPsbt.id } }
      .single { it.id == signedPsbt.id }
    broadcastTransaction.inputs.map { it.outpoint }.shouldContainExactly(selectedOutPoints)

    // The coin the customer left out is still unspent.
    wallet.unspentOutputs().first().map { it.outPoint }.shouldContain(otherUtxo.outPoint)

    app.returnFundsToTreasury()
  }

  testForBdk1AndBdk2("send all drains only the selected UTXO", isIsolatedTest = true) { app ->
    app.onboardFullAccountWithFakeHardware()

    val selectedUtxo = app.fundTwoUtxos().minBy { it.txOut.value }
    val selectedOutPoints = setOf(selectedUtxo.outPoint)

    val psbts = app.bitcoinWalletService.createPsbtsForSendAmount(
      sendAmount = SendAll,
      recipientAddress = app.treasuryWallet.getReturnAddress(),
      selectedOutPoints = selectedOutPoints
    ).shouldBeOk()

    listOfNotNull(psbts.fastest, psbts.thirtyMinutes, psbts.sixtyMinutes).forEach { psbt ->
      psbt.inputs.map { it.outpoint }.toSet().shouldBe(selectedOutPoints)
      // Draining one UTXO leaves no change: the selected value is split between send and fee.
      (psbt.amountSats + psbt.fee.amount.fractionalUnitValue.longValue().toULong())
        .shouldBe(selectedUtxo.txOut.value)
    }

    app.returnFundsToTreasury()
  }

  testForBdk1AndBdk2(
    "selection that cannot cover the send fails instead of adding other UTXOs",
    isIsolatedTest = true
  ) { app ->
    app.onboardFullAccountWithFakeHardware()

    // The whole wallet holds 50,000 sats, but the selected UTXO only holds 20,000.
    val selectedUtxo = app.fundTwoUtxos().minBy { it.txOut.value }
    val selectedOutPoints = setOf(selectedUtxo.outPoint)
    val sendAmount = ExactAmount(sats(25_000L))
    val recipientAddress = app.treasuryWallet.getReturnAddress()

    app.bitcoinWalletService.createPsbtsForSendAmount(
      sendAmount = sendAmount,
      recipientAddress = recipientAddress,
      selectedOutPoints = selectedOutPoints
    ).shouldBeErr(
      InsufficientFundsForSendError(
        "Error creating PSBT for 60 minutes. Selected UTXOs do not contain enough spendable value."
      )
    )

    app.bitcoinTransactionFeeEstimator.getFeesForTransaction(
      priorities = EstimatedTransactionPriority.entries,
      account = app.getActiveFullAccount(),
      recipientAddress = recipientAddress,
      amount = sendAmount,
      selectedOutPoints = selectedOutPoints
    ).shouldBeErrOfType<FeeEstimationError.InsufficientFundsError>()

    app.returnFundsToTreasury()
  }
})
