package build.wallet.bitcoin.transactions

import build.wallet.bitcoin.sync.ElectrumServer
import build.wallet.bitcoin.sync.ElectrumServerDetails
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Pending
import build.wallet.bitcoin.wallet.TestTxIn
import build.wallet.bitcoin.wallet.TestTxOut
import build.wallet.bitcoin.wallet.serializeTestTransaction
import build.wallet.feature.flags.setBdk2Enabled
import build.wallet.money.BitcoinMoney.Companion.sats
import build.wallet.testing.AppTester.Companion.launchNewApp
import build.wallet.testing.ext.addSomeFunds
import build.wallet.testing.ext.getActiveWallet
import build.wallet.testing.ext.onboardFullAccountWithFakeHardware
import build.wallet.testing.ext.returnFundsToTreasury
import build.wallet.testing.ext.waitForFunds
import build.wallet.testing.shouldBeOk
import build.wallet.testing.tags.TestTag.IsolatedTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString

/**
 * A BDK2 full scan drops an unconfirmed transaction that Electrum stopped reporting, as legacy
 * BDK's sync did. Several wallets (sweep sources, inactive keysets, inheritance claims) only ever
 * full scan, so without this a payment dropped from the mempool would stay in them forever.
 */
class FullScanEvictionFunctionalTests : FunSpec({

  test("full scan drops an unconfirmed transaction that left the mempool")
    .config(tags = setOf(IsolatedTest)) {
      val app = launchNewApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()
      app.addSomeFunds(amount = sats(50_000))
      app.waitForFunds { it.total == sats(50_000) }

      // Foreground syncs are incremental and evict on their own, so keep them from masking the
      // full scan's behavior.
      app.appSessionManager.appDidEnterBackground()

      val wallet = app.getActiveWallet()
      val utxo = wallet.unspentOutputs().first().single()
      val walletScript = utxo.txOut.scriptPubkey.rawOutputScript.toUByteArray().toByteArray()
      val externalScript = byteArrayOf(0x00, 0x14) + ByteArray(20) { 0x33 }

      // A spend of the wallet's output that only the proxy reports, standing in for an
      // unconfirmed transaction that is later dropped from the mempool.
      val input = TestTxIn(
        prevTxid = utxo.outPoint.txid.decodeHex().toByteArray().reversedArray(),
        vout = utxo.outPoint.vout.toInt(),
        witness = listOf(byteArrayOf(0x01), byteArrayOf(0x02))
      )
      val outputs = listOf(TestTxOut(value = 49_000, script = externalScript))
      val dropped = serializeTestTransaction(listOf(input), outputs)
      val droppedTxid = serializeTestTransaction(listOf(TestTxIn(input.prevTxid, input.vout, emptyList())), outputs)
        .toByteString().sha256().sha256().toByteArray().reversedArray().toHex()

      SubstitutingElectrumProxy().use { proxy ->
        proxy.substitution = SubstitutingElectrumProxy.Substitution(droppedTxid, dropped, listOf(walletScript))
        app.electrumServerSettingProvider.setUserDefinedServer(
          ElectrumServer.Custom(
            ElectrumServerDetails(protocol = "tcp", host = "127.0.0.1", port = proxy.port.toString())
          )
        )

        wallet.fullScan().shouldBeOk()
        wallet.transactions().first()
          .filter { it.confirmationStatus == Pending }
          .map { it.id }
          .shouldContain(droppedTxid)
        wallet.balance().first().total.shouldBe(sats(0))

        proxy.substitution = null
        wallet.fullScan().shouldBeOk()
        wallet.transactions().first().map { it.id }.shouldNotContain(droppedTxid)
        wallet.balance().first().total.shouldBe(sats(50_000))

        // The proxy relays unchanged now, so the wallet can still reach Electrum through it.
        app.returnFundsToTreasury()
      }
    }
})
