package build.wallet.bitcoin.wallet

import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount.ExactAmount
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.SIXTY_MINUTES
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtsForSendAmount
import build.wallet.feature.flags.setBdk2Enabled
import build.wallet.money.BitcoinMoney.Companion.sats
import build.wallet.testing.AppTester
import build.wallet.testing.AppTester.Companion.launchNewApp
import build.wallet.testing.ext.addSomeFunds
import build.wallet.testing.ext.getActiveFullAccount
import build.wallet.testing.ext.getActiveWallet
import build.wallet.testing.ext.mineBlock
import build.wallet.testing.ext.onboardFullAccountWithFakeHardware
import build.wallet.testing.ext.returnFundsToTreasury
import build.wallet.testing.ext.signPsbtWithHardware
import build.wallet.testing.ext.waitForFunds
import build.wallet.testing.shouldBeOk
import build.wallet.testing.tags.TestTag.IsolatedTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeSingleton
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import uniffi.bdk.Psbt as BdkV2Psbt

/**
 * Checks on regtest that PSBTs built for fee estimates, for the send flow's per-priority options,
 * and for speed-ups don't use up BDK2 change indices, and that broadcast change isn't reused.
 */
class SpendingWalletV2ChangeIndexFunctionalTests : FunSpec({

  test("unbroadcast PSBTs don't advance the change index and broadcast change isn't reused")
    .config(tags = setOf(IsolatedTest)) {
      val app = launchNewApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()
      app.getActiveWallet().shouldBeTypeOf<SpendingWalletV2Impl>()

      app.addSomeFunds(amount = sats(50_000L))
      app.waitForFunds { it.confirmed == sats(50_000L) }

      val recipientAddress = app.treasuryWallet.getReturnAddress()
      val sendAmount = ExactAmount(sats(10_000L))
      val outPoints = app.getActiveWallet().unspentOutputs().first().map { it.outPoint }.toSet()

      // Abandoned attempts: the fee screen (automatic and manual selection), the pre-built PSBT
      // flow, and the confirmation screen's one signed PSBT per fee option.
      val abandonedPsbts = buildList {
        repeat(3) {
          listOf(emptySet(), outPoints).forEach { selectedOutPoints ->
            app.bitcoinTransactionFeeEstimator.getFeesForTransaction(
              priorities = EstimatedTransactionPriority.entries,
              account = app.getActiveFullAccount(),
              recipientAddress = recipientAddress,
              amount = sendAmount,
              selectedOutPoints = selectedOutPoints
            ).shouldBeOk()
          }

          addAll(
            app.bitcoinWalletService.createPsbtsForSendAmount(
              sendAmount = sendAmount,
              recipientAddress = recipientAddress
            ).shouldBeOk().all()
          )

          val fees = app.bitcoinTransactionFeeEstimator.getFeesForTransaction(
            priorities = EstimatedTransactionPriority.entries,
            account = app.getActiveFullAccount(),
            recipientAddress = recipientAddress,
            amount = sendAmount
          ).shouldBeOk()
          fees.values.forEach { fee ->
            add(
              app.getActiveWallet().createSignedPsbt(
                SpendingWallet.PsbtConstructionMethod.Regular(
                  recipientAddress = recipientAddress,
                  amount = sendAmount,
                  feePolicy = FeePolicy.Absolute(fee)
                )
              ).shouldBeOk()
            )
          }
        }
      }

      // A fresh account has no change yet, so every PSBT pays change to the first change index.
      abandonedPsbts.map { it.changeIndex() }.shouldContainOnly(0u)
      abandonedPsbts.map { it.changeScript(app) }.toSet().shouldBeSingleton()

      // Broadcast one of the next attempt's PSBTs.
      val sentPsbt = app.bitcoinWalletService.createPsbtsForSendAmount(
        sendAmount = sendAmount,
        recipientAddress = recipientAddress
      ).shouldBeOk().sixtyMinutes
      sentPsbt.changeIndex().shouldBe(0u)
      app.bitcoinWalletService.broadcast(
        psbt = app.signPsbtWithHardware(sentPsbt),
        estimatedTransactionPriority = SIXTY_MINUTES
      ).shouldBeOk()
      app.mineBlock(sentPsbt.id)
      app.waitForFunds { it.confirmed == sats(50_000L) - sendAmount.money - sentPsbt.fee.amount }

      val nextPsbts = app.bitcoinWalletService.createPsbtsForSendAmount(
        sendAmount = sendAmount,
        recipientAddress = recipientAddress
      ).shouldBeOk().all()
      nextPsbts.map { it.changeIndex() }.shouldContainOnly(1u)
      nextPsbts.forEach { it.changeScript(app).shouldNotBe(sentPsbt.changeScript(app)) }

      app.returnFundsToTreasury()
    }

  test("abandoned fee bumps don't advance the change index and broadcast bump change isn't reused")
    .config(tags = setOf(IsolatedTest)) {
      val app = launchNewApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()
      app.getActiveWallet().shouldBeTypeOf<SpendingWalletV2Impl>()

      app.addSomeFunds(amount = sats(50_000L))
      app.waitForFunds { it.confirmed == sats(50_000L) }

      val recipientAddress = app.treasuryWallet.getReturnAddress()
      val sendAmount = ExactAmount(sats(10_000L))

      val originalPsbt = app.getActiveWallet().createSignedPsbt(
        SpendingWallet.PsbtConstructionMethod.Regular(
          recipientAddress = recipientAddress,
          amount = sendAmount,
          feePolicy = FeePolicy.Rate(FeeRate(1f))
        )
      ).shouldBeOk()
      originalPsbt.changeIndex().shouldBe(0u)
      app.bitcoinWalletService.broadcast(
        psbt = app.signPsbtWithHardware(originalPsbt),
        estimatedTransactionPriority = SIXTY_MINUTES
      ).shouldBeOk()

      suspend fun createFeeBump(
        txid: String,
        satsPerVByte: Float,
      ): Psbt =
        app.getActiveWallet().createSignedPsbt(
          SpendingWallet.PsbtConstructionMethod.FeeBump(txid = txid, feeRate = FeeRate(satsPerVByte))
        ).shouldBeOk()

      // Abandoned speed-up attempts. BDK drops the original's change output, which stays used,
      // and pays change to a new index.
      val abandonedBumps = (1..5).map { createFeeBump(originalPsbt.id, satsPerVByte = 2f + it) }
      abandonedBumps.map { it.changeIndex() }.shouldContainOnly(1u)

      val bumpPsbt = createFeeBump(originalPsbt.id, satsPerVByte = 10f)
      bumpPsbt.changeIndex().shouldBe(1u)
      app.bitcoinWalletService.broadcast(
        psbt = app.signPsbtWithHardware(bumpPsbt),
        estimatedTransactionPriority = FASTEST
      ).shouldBeOk()
      app.mineBlock(bumpPsbt.id)
      app.waitForFunds { it.confirmed == sats(50_000L) - sendAmount.money - bumpPsbt.fee.amount }

      // Index 0 is the replaced transaction's change and index 1 the bump's: neither is reused.
      val nextPsbts = app.bitcoinWalletService.createPsbtsForSendAmount(
        sendAmount = sendAmount,
        recipientAddress = recipientAddress
      ).shouldBeOk().all()
      nextPsbts.map { it.changeIndex() }.shouldContainOnly(2u)

      app.returnFundsToTreasury()
    }
})

private fun PsbtsForSendAmount.all(): List<Psbt> = listOfNotNull(fastest, thirtyMinutes, sixtyMinutes)

private suspend fun Psbt.changeScript(app: AppTester): List<UByte> =
  outputs.single { app.getActiveWallet().isMine(it.scriptPubkey).shouldBeOk() }
    .scriptPubkey.rawOutputScript

/**
 * Reads the change output's index from its BIP-32 derivation paths, which end in
 * `/<keychain>/<index>`. Every key in the multisig descriptor derives at the same index.
 */
private fun Psbt.changeIndex(): UInt {
  val outputs = Json.parseToJsonElement(BdkV2Psbt(base64).jsonSerialize())
    .jsonObject.getValue("outputs").jsonArray
  val changePaths = outputs
    .map { output -> output.derivationPaths().map { it.split("/").takeLast(2) }.toSet() }
    .filter { it.isNotEmpty() }
  val (keychain, index) = changePaths.single().single()
  keychain.shouldBe("1")
  return index.toUInt()
}

private fun JsonElement.derivationPaths(): List<String> =
  when (this) {
    is JsonObject -> values.flatMap { it.derivationPaths() }
    is JsonArray -> flatMap { it.derivationPaths() }
    is JsonPrimitive -> listOfNotNull(content.takeIf { isString && DERIVATION_PATH.matches(it) })
  }

private val DERIVATION_PATH = Regex("""(m/)?(\d+['h]?/)+\d+""")
