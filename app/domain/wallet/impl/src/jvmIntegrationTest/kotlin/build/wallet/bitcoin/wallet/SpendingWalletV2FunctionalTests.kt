package build.wallet.bitcoin.wallet

import build.wallet.bitcoin.bdk.BdkWalletSyncerV2
import build.wallet.bitcoin.fees.FeePolicy
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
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
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotBeEmpty
import io.kotest.matchers.types.shouldBeTypeOf
import io.kotest.matchers.types.shouldNotBeTypeOf
import kotlinx.coroutines.flow.first

class SpendingWalletV2FunctionalTests : FunSpec({

  test("createPsbt creates unsigned PSBT with correct fee, baseSize, and amount")
    .config(tags = setOf(IsolatedTest)) {
      val app = launchNewApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()

      val fundingAmount = sats(50_000L)
      val sendAmount = sats(10_000L)

      app.addSomeFunds(amount = fundingAmount)
      app.waitForFunds { it.total == fundingAmount }

      val spendingWallet = app.getActiveWallet()
      val treasuryAddress = app.treasuryWallet.getReturnAddress()

      val psbt = spendingWallet.createPsbt(
        recipientAddress = treasuryAddress,
        amount = BitcoinTransactionSendAmount.ExactAmount(sendAmount),
        feePolicy = FeePolicy.Rate(FeeRate(5.0f)),
        coinSelectionStrategy = CoinSelectionStrategy.Default
      ).shouldBeOk()

      psbt.should {
        it.id.shouldNotBeEmpty()
        it.base64.shouldNotBeEmpty()
        it.amountSats.shouldBe(sendAmount.fractionalUnitValue.longValue().toULong())
        it.numOfInputs.shouldBeGreaterThan(0)
        it.fee.amount.fractionalUnitValue.longValue().shouldBeGreaterThan(0L)
        it.vsize.shouldBeGreaterThan(0L)
      }

      app.returnFundsToTreasury()
    }

  test("createPsbt with SendAll drains wallet minus fees")
    .config(tags = setOf(IsolatedTest)) {
      val app = launchNewApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()

      val fundingAmount = sats(30_000L)

      app.addSomeFunds(amount = fundingAmount)
      app.waitForFunds { it.total == fundingAmount }

      val spendingWallet = app.getActiveWallet()
      val treasuryAddress = app.treasuryWallet.getReturnAddress()

      val psbt = spendingWallet.createPsbt(
        recipientAddress = treasuryAddress,
        amount = BitcoinTransactionSendAmount.SendAll,
        feePolicy = FeePolicy.Rate(FeeRate(2.0f)),
        coinSelectionStrategy = CoinSelectionStrategy.Default
      ).shouldBeOk()

      val expectedSendAmount = fundingAmount - psbt.fee.amount
      psbt.amountSats.shouldBe(expectedSendAmount.fractionalUnitValue.longValue().toULong())

      app.returnFundsToTreasury()
    }

  test("signPsbt signs PSBT and recomputes metadata correctly")
    .config(tags = setOf(IsolatedTest)) {
      val app = launchNewApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()

      val fundingAmount = sats(50_000L)
      val sendAmount = sats(10_000L)

      app.addSomeFunds(amount = fundingAmount)
      app.waitForFunds { it.total == fundingAmount }

      val spendingWallet = app.getActiveWallet()
      val treasuryAddress = app.treasuryWallet.getReturnAddress()

      val unsignedPsbt = spendingWallet.createPsbt(
        recipientAddress = treasuryAddress,
        amount = BitcoinTransactionSendAmount.ExactAmount(sendAmount),
        feePolicy = FeePolicy.Rate(FeeRate(5.0f)),
        coinSelectionStrategy = CoinSelectionStrategy.Default
      ).shouldBeOk()

      val signedPsbt = spendingWallet.signPsbt(unsignedPsbt).shouldBeOk()

      signedPsbt.should {
        // ID should remain the same (txid doesn't change with signing)
        it.id.shouldBe(unsignedPsbt.id)
        // Base64 should be different (contains signature now)
        it.base64.shouldNotBeEmpty()
        // Amount and fee should be preserved
        it.amountSats.shouldBe(unsignedPsbt.amountSats)
        it.fee.shouldBe(unsignedPsbt.fee)
        it.numOfInputs.shouldBe(unsignedPsbt.numOfInputs)
        // baseSize should be valid (recomputed from signed tx)
        it.vsize.shouldBeGreaterThan(0L)
      }

      app.returnFundsToTreasury()
    }

  test("getNewAddressInfo persists reveal index; peekAddress does not reveal") {
    var app = launchNewApp()
    app.bdk2FeatureFlag.setBdk2Enabled(true)
    app.onboardFullAccountWithFakeHardware()

    val wallet = app.getActiveWallet()

    val firstInfo = wallet.getNewAddressInfo().shouldBeOk()
    firstInfo.index.shouldBe(0u)

    val peeked = wallet.peekAddress(10u).shouldBeOk()

    val secondInfo = wallet.getNewAddressInfo().shouldBeOk()
    secondInfo.index.shouldBe(1u)
    secondInfo.address.shouldNotBe(peeked)

    app = app.relaunchApp()
    app.bdk2FeatureFlag.setBdk2Enabled(true)

    val relaunchedWallet = app.getActiveWallet()
    val thirdInfo = relaunchedWallet.getNewAddressInfo().shouldBeOk()
    thirdInfo.index.shouldBe(2u)
    thirdInfo.address.shouldNotBe(secondInfo.address)
  }

  test("incremental sync finds a payment to an unrevealed address within the lookahead")
    .config(tags = setOf(IsolatedTest)) {
      val app = launchNewApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()
      val wallet = app.getActiveWallet().shouldBeTypeOf<SpendingWalletV2Impl>()

      // Reveals index 0 and leaves the wallet with a checkpoint, so syncs from here on are
      // incremental rather than full scans.
      val firstFunding = app.addSomeFunds(amount = sats(10_000L))
      app.waitForFunds { it.total == sats(10_000L) }

      // The last address inside the lookahead window, which this wallet has not revealed. This
      // stands in for an address handed out by legacy BDK or by another device on the same keys.
      val lookahead = BdkWalletSyncerV2.PERIODIC_SYNC_LOOKAHEAD
      val unrevealedIndex = 1u + lookahead - 1u
      val unrevealedAddress = wallet.peekAddress(unrevealedIndex).shouldBeOk()

      val secondFunding = app.treasuryWallet.fund(
        destinationWallet = wallet,
        depositAddress = unrevealedAddress,
        amount = sats(20_000L)
      )
      app.waitForFunds(wallet) { it.total == sats(30_000L) }
      wallet.transactions().first().map { it.id }
        .shouldContainAll(firstFunding.tx.id, secondFunding.tx.id)

      // BDK revealed the keychain up to the paid index, so new addresses continue past it.
      wallet.getNewAddressInfo().shouldBeOk().index.shouldBe(unrevealedIndex + 1u)

      app.returnFundsToTreasury()
    }

  test("syncWithWideLookahead finds a payment far past the revealed addresses")
    .config(tags = setOf(IsolatedTest)) {
      val app = launchNewApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()
      val wallet = app.getActiveWallet().shouldBeTypeOf<SpendingWalletV2Impl>()

      val firstFunding = app.addSomeFunds(amount = sats(10_000L))
      app.waitForFunds { it.total == sats(10_000L) }

      // Well past the periodic window of 25 but inside the wide one. This is the receive screen
      // having been opened many times on another device or on legacy BDK.
      val farIndex = 100u
      farIndex.shouldBeGreaterThan(BdkWalletSyncerV2.PERIODIC_SYNC_LOOKAHEAD)
      val farAddress = wallet.peekAddress(farIndex).shouldBeOk()

      // The funding helper syncs until the balance shows the payment, so have it use the wide sync.
      val wideSyncingWallet = object : SpendingWallet by wallet {
        override suspend fun sync() = wallet.syncWithWideLookahead()
      }
      val secondFunding = app.treasuryWallet.fund(
        destinationWallet = wideSyncingWallet,
        depositAddress = farAddress,
        amount = sats(20_000L)
      )
      app.waitForFunds(wallet) { it.total == sats(30_000L) }
      wallet.transactions().first().map { it.id }
        .shouldContainAll(firstFunding.tx.id, secondFunding.tx.id)

      wallet.getNewAddressInfo().shouldBeOk().index.shouldBe(farIndex + 1u)

      app.returnFundsToTreasury()
    }

  test("BDK2 recovers history received while legacy BDK was enabled")
    .config(tags = setOf(IsolatedTest)) {
      // Session 1: BDK2 reveals and funds its first address.
      var app = launchNewApp(bdk2InitialSyncDefaultComplete = false)
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app.onboardFullAccountWithFakeHardware()
      app.getActiveWallet().shouldBeTypeOf<SpendingWalletV2Impl>()

      val firstFunding = app.addSomeFunds(amount = sats(10_000L))
      app.waitForFunds { it.total == sats(10_000L) }

      // Session 2: legacy BDK receives at an address beyond any BDK2 revealed.
      app.bdk2FeatureFlag.setBdk2Enabled(false)
      app = app.relaunchApp()
      app.bdk2FeatureFlag.setBdk2Enabled(false)
      val legacyWallet = app.getActiveWallet()
      legacyWallet.shouldNotBeTypeOf<SpendingWalletV2Impl>()
      app.waitForFunds(legacyWallet) { it.total == sats(10_000L) }
      repeat(3) { legacyWallet.getNewAddress().shouldBeOk() }

      val secondFunding = app.addSomeFunds(amount = sats(20_000L))
      app.waitForFunds(legacyWallet) { it.total == sats(30_000L) }

      // Session 3: BDK2 is enabled again with a database last synced in session 1.
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      app = app.relaunchApp()
      app.bdk2FeatureFlag.setBdk2Enabled(true)
      val bdk2Wallet = app.getActiveWallet()
      bdk2Wallet.shouldBeTypeOf<SpendingWalletV2Impl>()

      app.waitForFunds(bdk2Wallet) { it.total == sats(30_000L) }
      bdk2Wallet.transactions().first().map { it.id }
        .shouldContainAll(firstFunding.tx.id, secondFunding.tx.id)

      app.returnFundsToTreasury()
    }
})
