package build.wallet.bitcoin.transactions

import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.sync.ElectrumServer
import build.wallet.bitcoin.sync.ElectrumServerDetails
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Pending
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.bitcoin.wallet.TestTxIn
import build.wallet.bitcoin.wallet.TestTxOut
import build.wallet.bitcoin.wallet.serializeTestTransaction
import build.wallet.feature.setFlagValue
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
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import build.wallet.withRealTimeout
import io.kotest.core.spec.style.FunSpec
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString
import kotlin.time.Duration.Companion.seconds

/**
 * Speed Up only signs a replacement for an original this wallet signed: it signs replacements for
 * transactions the wallet signed, and refuses one for an unconfirmed transaction the wallet didn't
 * sign.
 */
class SpeedUpOriginalAuthorizationFunctionalTests : FunSpec({

  /** Waits until the wallet's transaction data has [txid] as a pending transaction. */
  suspend fun AppTester.awaitPending(txid: String): BitcoinTransaction {
    bitcoinWalletService.sync().shouldBeOk()
    return withRealTimeout(30.seconds) {
      bitcoinWalletService.transactionsData().filterNotNull()
        .first { data -> data.transactions.any { it.id == txid && it.confirmationStatus == Pending } }
        .transactions.single { it.id == txid }
    }
  }

  /** Sends [amount] to the treasury at 1 sat/vB so that Speed Up has room to raise the fee. */
  suspend fun AppTester.sendToTreasury(amount: BitcoinTransactionSendAmount): BitcoinTransaction {
    val psbt = getActiveWallet().createSignedPsbt(
      PsbtConstructionMethod.Regular(
        recipientAddress = treasuryWallet.getReturnAddress(),
        amount = amount,
        feePolicy = FeePolicy.Rate(FeeRate(1.0f))
      )
    ).shouldBeOk()
    val signed = signPsbtWithHardware(psbt)
    bitcoinBlockchain.broadcast(signed).shouldBeOk()
    return awaitPending(signed.id)
  }

  /**
   * Prepares a Speed Up, then signs and broadcasts it so the mempool checks the replacement too.
   * Waits for the wallet to see the replacement so later spends don't use the original's outputs.
   */
  suspend fun AppTester.speedUp(transaction: BitcoinTransaction) {
    val speedUp = speedUpTransactionService
      .prepareTransactionSpeedUp(getActiveFullAccount(), transaction)
      .shouldBeOk()
    val replacement = signPsbtWithHardware(speedUp.psbt)
    bitcoinBlockchain.broadcast(replacement).shouldBeOk()
    awaitPending(replacement.id)
  }

  testForBdk1AndBdk2("Speed Up signs a replacement for a payment the wallet signed", isIsolatedTest = true) { app ->
    app.speedUpTransactionFeatureFlag.setFlagValue(true)
    app.onboardFullAccountWithFakeHardware()
    app.addSomeFunds(amount = sats(50_000))
    app.waitForFunds { it.total == sats(50_000) }

    val original = app.sendToTreasury(BitcoinTransactionSendAmount.ExactAmount(sats(10_000)))
    app.speedUp(original)

    app.returnFundsToTreasury()
  }

  // BDK2 bumps a sweep with FeeBumpWithDrain and legacy BDK with allow_shrinking. Either way the
  // replacement pays the fee out of the sweep's only output.
  testForBdk1AndBdk2("Speed Up signs a replacement for a sweep the wallet signed", isIsolatedTest = true) { app ->
    app.speedUpTransactionFeatureFlag.setFlagValue(true)
    app.onboardFullAccountWithFakeHardware()
    app.addSomeFunds(amount = sats(25_000))
    app.waitForFunds { it.total == sats(25_000) }

    val original = app.sendToTreasury(BitcoinTransactionSendAmount.SendAll)
    app.speedUp(original)
  }

  testForBdk1AndBdk2("Speed Up refuses to sign a replacement for an original the wallet didn't sign", isIsolatedTest = true) { app ->
    app.speedUpTransactionFeatureFlag.setFlagValue(true)
    app.onboardFullAccountWithFakeHardware()
    app.addSomeFunds(amount = sats(50_000))
    app.waitForFunds { it.total == sats(50_000) }
    // A second output for BDK to add to the replacement to pay the higher fee. BDK treats the
    // unsigned spend's output to the wallet as a payment, so it can't take the fee from it.
    app.addSomeFunds(amount = sats(50_000))
    app.waitForFunds { it.total == sats(100_000) }

    val utxo = app.getActiveWallet().unspentOutputs().first().first()
    val walletScript = utxo.txOut.scriptPubkey.rawOutputScript.toUByteArray().toByteArray()
    val externalScript = byteArrayOf(0x00, 0x14) + ByteArray(20) { 0x22 }

    // Spends a wallet output to an external script and back to the wallet, but with a witness none
    // of the wallet's keys produced.
    val input = TestTxIn(
      prevTxid = utxo.outPoint.txid.decodeHex().toByteArray().reversedArray(),
      vout = utxo.outPoint.vout.toInt(),
      witness = listOf(byteArrayOf(0x01), byteArrayOf(0x02))
    )
    val outputs = listOf(
      TestTxOut(value = 25_000, script = externalScript),
      TestTxOut(value = utxo.txOut.value.toLong() - 25_000 - 300, script = walletScript)
    )
    val unsigned = serializeTestTransaction(listOf(input), outputs)
    val unsignedTxid = serializeTestTransaction(listOf(TestTxIn(input.prevTxid, input.vout, emptyList())), outputs)
      .toByteString().sha256().sha256().toByteArray().reversedArray().toHex()

    SubstitutingElectrumProxy().use { proxy ->
      proxy.substitution = SubstitutingElectrumProxy.Substitution(unsignedTxid, unsigned, listOf(walletScript))
      app.electrumServerSettingProvider.setUserDefinedServer(
        ElectrumServer.Custom(
          ElectrumServerDetails(protocol = "tcp", host = "127.0.0.1", port = proxy.port.toString())
        )
      )

      val original = app.awaitPending(unsignedTxid)
      app.speedUpTransactionService
        .prepareTransactionSpeedUp(app.getActiveFullAccount(), original)
        .shouldBeErrOfType<SpeedUpTransactionError.VerificationFailed>()
    }
  }
})
