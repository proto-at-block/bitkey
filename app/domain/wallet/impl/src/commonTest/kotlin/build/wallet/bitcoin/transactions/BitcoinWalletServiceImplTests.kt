@file:OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)

package build.wallet.bitcoin.transactions

import app.cash.turbine.test
import build.wallet.account.AccountServiceFake
import build.wallet.account.AccountStatus.ActiveAccount
import build.wallet.bdk.bindings.BdkError
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.address.someBitcoinAddress
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.blockchain.BitcoinBlockchainMock
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimatorMock
import build.wallet.bitcoin.fees.FeeRate
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.wallet.CoinSelectionStrategy
import build.wallet.bitcoin.wallet.ImmatureCoinbaseUtxosError
import build.wallet.bitcoin.wallet.SpendingWallet.PsbtConstructionMethod
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitcoin.wallet.shouldBeZero
import build.wallet.bitkey.f8e.FullAccountId
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.KeyboxMock2
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.awaitNoEvents
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.awaitUntilNotNull
import build.wallet.coroutines.turbine.turbines
import build.wallet.keybox.wallet.AppSpendingWalletProviderMock
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.money.currency.EUR
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryMock
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.exchange.EURtoBTC
import build.wallet.money.exchange.ExchangeRateServiceFake
import build.wallet.money.exchange.USDtoBTC
import build.wallet.money.matchers.shouldBeZero
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.platform.app.AppSessionState
import build.wallet.testing.shouldBeErr
import build.wallet.testing.shouldBeErrOfType
import build.wallet.testing.shouldBeOk
import build.wallet.time.ClockFake
import build.wallet.time.someInstant
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

class BitcoinWalletServiceImplTests : FunSpec({

  val account = FullAccountMock
  val wallet = SpendingWalletMock(turbines::create, account.keybox.activeSpendingKeyset.localId)

  val newAccount = account.copy(keybox = KeyboxMock2)
  val newWallet =
    SpendingWalletMock(turbines::create, newAccount.keybox.activeSpendingKeyset.localId)

  val accountService = AccountServiceFake()
  val fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryMock(turbines::create)
  val exchangeRateService = ExchangeRateServiceFake()
  val outgoingTransactionDetailDao = OutgoingTransactionDetailDaoMock(turbines::create)
  val clock = ClockFake()
  val bitcoinBlockchain = BitcoinBlockchainMock(turbines::create, clock)
  val appSessionManager = AppSessionManagerFake()
  val currencyConverter = CurrencyConverterFake()
  val appSpendingWalletProvider = AppSpendingWalletProviderMock(wallet)
  val syncFrequency = 100.milliseconds

  lateinit var service: BitcoinWalletServiceImpl

  beforeTest {
    service = BitcoinWalletServiceImpl(
      currencyConverter = currencyConverter,
      accountService = accountService,
      appSpendingWalletProvider = appSpendingWalletProvider,
      fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
      appSessionManager = appSessionManager,
      exchangeRateService = exchangeRateService,
      outgoingTransactionDetailDao = outgoingTransactionDetailDao,
      bitcoinBlockchain = bitcoinBlockchain,
      feeRateEstimator = BitcoinFeeRateEstimatorMock(),
      bitcoinWalletSyncFrequency = BitcoinWalletSyncFrequency(syncFrequency)
    )
    clock.reset()
    wallet.reset()
    outgoingTransactionDetailDao.reset()
    fiatCurrencyPreferenceRepository.reset()
    appSessionManager.reset()
    currencyConverter.reset()
    exchangeRateService.reset()
    bitcoinBlockchain.reset()
    appSpendingWalletProvider.spendingWallet = wallet

    accountService.reset()
    accountService.accountState.value = Ok(ActiveAccount(account))
  }

  test("transactions data updates appropriately") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()

      awaitUntilNotNull().apply {
        balance.shouldBeZero()
        transactions.shouldBeEmpty()
        fiatBalance.shouldNotBeNull().shouldBeZero()
      }

      // Update a transaction
      wallet.transactionsFlow.value = listOf(BitcoinTransactionFake)

      with(awaitItem().shouldNotBeNull()) {
        balance.shouldBeZero()
        transactions.shouldContainExactly(BitcoinTransactionFake)
      }

      // Update the balance
      wallet.balanceFlow.value = BitcoinBalanceFake

      with(awaitItem().shouldNotBeNull()) {
        balance.shouldBe(BitcoinBalanceFake)
        transactions.run { shouldContainExactly(BitcoinTransactionFake) }
        fiatBalance.shouldBe(FiatMoney.usd(dollars = 0.003))
      }

      // Update the currency preference
      fiatCurrencyPreferenceRepository.internalFiatCurrencyPreference.value = EUR
      with(awaitItem().shouldNotBeNull()) {
        balance.shouldBe(BitcoinBalanceFake)
        transactions.shouldContainExactly(BitcoinTransactionFake)
        fiatBalance.shouldNotBeNull().shouldBe(FiatMoney.eur(0.003))
      }

      // Update the exchange rate
      currencyConverter.conversionRate = 5.0
      // This exchange rate isn't used due to fakes, but changing it should trigger a recalculation.
      exchangeRateService.exchangeRates.value = listOf(EURtoBTC(0.05))
      with(awaitItem().shouldNotBeNull()) {
        balance.shouldBe(BitcoinBalanceFake)
        transactions.shouldContainExactly(BitcoinTransactionFake)
        fiatBalance.shouldNotBeNull().shouldBe(FiatMoney.eur(0.005))
      }
    }
  }

  test("zero balance should be updated when fiat currency preference is changed") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()

      awaitUntilNotNull().apply {
        balance.shouldBeZero()
        transactions.shouldBeEmpty()
        fiatBalance.shouldNotBeNull().shouldBe(FiatMoney.usd(0))
      }

      // Update the currency preference
      fiatCurrencyPreferenceRepository.internalFiatCurrencyPreference.value = EUR
      with(awaitItem().shouldNotBeNull()) {
        balance.shouldBeZero()
        transactions.shouldBeEmpty()
        fiatBalance.shouldNotBeNull().shouldBe(FiatMoney.eur(0))
      }
    }
  }

  test("no exchange rate returns null fiat balance") {
    // Fake a missing exchange rate
    currencyConverter.conversionRate = null

    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()

      awaitUntil { it != null }

      wallet.balanceFlow.value = BitcoinBalanceFake
      with(awaitItem().shouldNotBeNull()) {
        balance.shouldBe(BitcoinBalanceFake)
        transactions.shouldBeEmpty()
        fiatBalance.shouldBeNull()
      }

      // Restore the fake conversation rate
      currencyConverter.reset()
      // This exchange rate isn't used due to fakes, but changing it should trigger a recalculation.
      exchangeRateService.exchangeRates.value = listOf(USDtoBTC(0.03))
      with(awaitItem().shouldNotBeNull()) {
        balance.shouldBe(BitcoinBalanceFake)
        fiatBalance.shouldNotBeNull().shouldBe(FiatMoney.usd(0.003))
      }
    }
  }

  test("sync transactions") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()

      awaitUntilNotNull().apply {
        balance.shouldBeZero()
        transactions.shouldBeEmpty()
      }

      service.sync()

      wallet.syncCalls.awaitItem()
    }
  }

  test("syncWithWideLookahead syncs the wallet with the wide window") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()

      awaitUntilNotNull()

      service.syncWithWideLookahead()

      wallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.WideLookaheadSync)
    }
  }

  test("initialize wallet and launch periodic sync") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    wallet.initializeCalls.awaitItem()
    wallet.launchPeriodicSyncCalls.awaitItem()
    wallet.syncCalls.awaitItem()

    // Changing the account should retrigger syncs
    appSpendingWalletProvider.spendingWallet = newWallet
    accountService.accountState.value = Ok(ActiveAccount(newAccount))

    newWallet.initializeCalls.awaitItem().shouldBe(Unit)
    newWallet.launchPeriodicSyncCalls.awaitItem()
    newWallet.syncCalls.awaitItem()
  }

  test("foregrounding the app should cause an immediate sync") {
    appSessionManager.appSessionState.value = AppSessionState.BACKGROUND
    val backgroundScope = createBackgroundScope()
    backgroundScope.launch {
      service.executeWork()
    }

    wallet.initializeCalls.awaitItem()
    wallet.launchPeriodicSyncCalls.awaitItem()

    // Background & foreground the app should trigger an immediate call to sync
    backgroundScope.launch {
      appSessionManager.appSessionState.value = AppSessionState.FOREGROUND
    }

    // Foregrounding checks a wider window of unrevealed addresses than the periodic sync does.
    wallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.WideLookaheadSync)
  }

  test("wallet is updated when keyset changes") {
    createBackgroundScope().launch {
      service.executeWork()
    }
    wallet.initializeCalls.awaitItem()
    wallet.launchPeriodicSyncCalls.awaitItem()
    wallet.syncCalls.awaitItem()

    service.spendingWallet().test {
      awaitUntil(wallet)

      appSpendingWalletProvider.spendingWallet = newWallet
      accountService.accountState.value = Ok(ActiveAccount(newAccount))

      awaitItem().shouldBe(newWallet)
      newWallet.initializeCalls.awaitItem()
      newWallet.launchPeriodicSyncCalls.awaitItem()
      newWallet.syncCalls.awaitItem()
    }
  }

  test("wallet is not updated when keyset do not change") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.spendingWallet().test {
      awaitUntil(wallet)
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()

      // Change some account data but keep the spending keys
      val differentAccountSameKeys = newAccount.copy(accountId = FullAccountId("new-account-id"))
      accountService.accountState.value = Ok(ActiveAccount(differentAccountSameKeys))
      delay(syncFrequency)
      awaitNoEvents()

      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
    }
  }

  test("broadcast transaction") {
    createBackgroundScope().launch {
      service.executeWork()
    }
    wallet.initializeCalls.awaitItem()
    wallet.launchPeriodicSyncCalls.awaitItem()
    wallet.syncCalls.awaitItem()

    service.broadcast(PsbtMock, estimatedTransactionPriority = FASTEST).shouldBeOk()

    wallet.syncCalls.awaitItem()

    bitcoinBlockchain.broadcastCalls.awaitItem().shouldBe(PsbtMock)
    outgoingTransactionDetailDao.insertCalls.awaitItem()
    outgoingTransactionDetailDao.broadcastTimeForTransaction("abcdef")
      .shouldBe(someInstant)
    outgoingTransactionDetailDao.confirmationTimeForTransaction("abcdef")
      .shouldBe(someInstant + 10.minutes)
    wallet.recordedBroadcasts.shouldContainExactly(PsbtMock)
  }

  test("broadcast records the transaction in the wallet when the sync after it fails") {
    createBackgroundScope().launch {
      service.executeWork()
    }
    wallet.initializeCalls.awaitItem()
    wallet.launchPeriodicSyncCalls.awaitItem()
    wallet.syncCalls.awaitItem()

    wallet.syncResult = Err(Error("sync failed"))
    service.broadcast(PsbtMock, estimatedTransactionPriority = FASTEST).shouldBeErrOfType<Error>()

    bitcoinBlockchain.broadcastCalls.awaitItem().shouldBe(PsbtMock)
    outgoingTransactionDetailDao.insertCalls.awaitItem()
    wallet.syncCalls.awaitItem()
    wallet.recordedBroadcasts.shouldContainExactly(PsbtMock)
  }

  test("broadcast records a published transaction when the caller is cancelled") {
    createBackgroundScope().launch {
      service.executeWork()
    }
    wallet.initializeCalls.awaitItem()
    wallet.launchPeriodicSyncCalls.awaitItem()
    wallet.syncCalls.awaitItem()

    val publish = CompletableDeferred<Unit>()
    bitcoinBlockchain.onBroadcast = { publish.await() }
    val broadcast = launch {
      service.broadcast(PsbtMock, estimatedTransactionPriority = FASTEST)
    }
    bitcoinBlockchain.broadcastCalls.awaitItem().shouldBe(PsbtMock)

    // The send screen closes while the transaction is being published.
    broadcast.cancel()
    publish.complete(Unit)
    broadcast.join()

    wallet.recordedBroadcasts.shouldContainExactly(PsbtMock)
    // These fakes don't suspend, so the rest of the broadcast runs before cancellation lands.
    outgoingTransactionDetailDao.insertCalls.awaitItem()
    wallet.syncCalls.awaitItem()
  }

  test("failed broadcast keeps its change reserved but records nothing in the wallet") {
    createBackgroundScope().launch {
      service.executeWork()
    }
    wallet.initializeCalls.awaitItem()
    wallet.launchPeriodicSyncCalls.awaitItem()
    wallet.syncCalls.awaitItem()

    bitcoinBlockchain.broadcastResult = Err(BdkError.Generic(cause = null, message = "rejected"))
    service.broadcast(PsbtMock, estimatedTransactionPriority = FASTEST).shouldBeErrOfType<BdkError>()

    bitcoinBlockchain.broadcastCalls.awaitItem().shouldBe(PsbtMock)
    // The transaction may have been published even though the broadcast failed.
    wallet.reservedChange.shouldContainExactly(PsbtMock)
    wallet.recordedBroadcasts.shouldBeEmpty()
  }

  test("load transactions data") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    wallet.initializeCalls.awaitItem()
    wallet.launchPeriodicSyncCalls.awaitItem()
    wallet.syncCalls.awaitItem()

    service.transactionsData().test {
      awaitUntil { it != null }
    }
  }

  test("building psbts for exact amount - all priorities succeed") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      // loaded otNull()
      awaitUntil { it != null }

      val sendAmount = BitcoinTransactionSendAmount.ExactAmount(
        money = BitcoinMoney.sats(1_000_000)
      )

      val psbts = service.createPsbtsForSendAmount(
        sendAmount = sendAmount,
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = emptySet()
      )
        .shouldBeOk()

      psbts.fastest.shouldNotBeNull()
      psbts.thirtyMinutes.shouldNotBeNull()
      psbts.sixtyMinutes.shouldNotBeNull()
    }
  }

  test("building psbts for exact amount - errors if sixty minutes psbt not created") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    val psbtError = Error("BDK failed")
    wallet.createSignedPsbtResult = Err(psbtError)

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      // loaded data
      awaitUntil { it != null }

      val sendAmount = BitcoinTransactionSendAmount.ExactAmount(
        money = BitcoinMoney.sats(1_000_000)
      )

      service.createPsbtsForSendAmount(
        sendAmount = sendAmount,
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = emptySet()
      )
        .shouldBeErr(Error("Error creating PSBT for 60 minutes (Error)"))
    }
  }

  test("building psbts with a selection - insufficient funds error omits BDK details") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    wallet.createSignedPsbtResult = Err(
      BdkError.InsufficientFunds(
        cause = Error("needed 25000 sats, available 20000 sats"),
        message = "needed 25000 sats, available 20000 sats"
      )
    )

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      awaitUntil { it != null }

      service.createPsbtsForSendAmount(
        sendAmount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(25_000)),
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
      ).shouldBeErr(
        InsufficientFundsForSendError(
          "Error creating PSBT for 60 minutes. Selected UTXOs do not contain enough spendable value."
        )
      )
    }
  }

  test("building psbts for send all - all priorities succeed") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      awaitUntil { it != null }

      val psbts = service.createPsbtsForSendAmount(
        sendAmount = BitcoinTransactionSendAmount.SendAll,
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = emptySet()
      ).shouldBeOk()

      psbts.fastest.shouldNotBeNull()
      psbts.thirtyMinutes.shouldNotBeNull()
      psbts.sixtyMinutes.shouldNotBeNull()
    }
  }

  test("building psbts for send all - keeps slower psbt when faster priorities fail") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    wallet.createSignedPsbtResultsByFeeRate[FeeRate(2.0f)] = Err(
      BdkError.InsufficientFunds(cause = null, message = null)
    )

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      awaitUntil { it != null }

      val psbts = service.createPsbtsForSendAmount(
        sendAmount = BitcoinTransactionSendAmount.SendAll,
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
      ).shouldBeOk()

      psbts.sixtyMinutes.shouldNotBeNull()
      psbts.thirtyMinutes.shouldBeNull()
      psbts.fastest.shouldBeNull()
    }
  }

  test("building psbts for send all - keeps slower psbts when fastest priority fails") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    wallet.createSignedPsbtResultsByFeeRate[FeeRate(3.0f)] = Err(
      BdkError.InsufficientFunds(cause = null, message = null)
    )

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      awaitUntil { it != null }

      val psbts = service.createPsbtsForSendAmount(
        sendAmount = BitcoinTransactionSendAmount.SendAll,
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = emptySet()
      ).shouldBeOk()

      psbts.sixtyMinutes.shouldNotBeNull()
      psbts.thirtyMinutes.shouldNotBeNull()
      psbts.fastest.shouldBeNull()
    }
  }

  test("building psbts for exact amount - manual selection spends only selected UTXOs") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    val selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      awaitUntil { it != null }

      service.createPsbtsForSendAmount(
        sendAmount = BitcoinTransactionSendAmount.ExactAmount(BitcoinMoney.sats(1_000_000)),
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = selectedOutPoints
      ).shouldBeOk()

      // The fastest PSBT is built last. Without manual selection it would reuse the previous
      // PSBT's inputs as Preselected, which lets BDK add more.
      wallet.lastCreateSignedPsbtConstructionType
        .shouldBeTypeOf<PsbtConstructionMethod.Regular>()
        .coinSelectionStrategy
        .shouldBe(CoinSelectionStrategy.ManuallySelected(selectedOutPoints))
    }
  }

  test("building psbts for send all - manual selection spends only selected UTXOs") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    val selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      awaitUntil { it != null }

      service.createPsbtsForSendAmount(
        sendAmount = BitcoinTransactionSendAmount.SendAll,
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = selectedOutPoints
      ).shouldBeOk()

      wallet.lastCreateSignedPsbtConstructionType
        .shouldBeTypeOf<PsbtConstructionMethod.Regular>()
        .coinSelectionStrategy
        .shouldBe(CoinSelectionStrategy.ManuallySelected(selectedOutPoints))
    }
  }

  test("building psbts with a selection - immature coinbase error keeps its type") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    val selectedOutPoints = setOf(BdkOutPoint(txid = "selected", vout = 0u))
    val immatureCoinbaseError = ImmatureCoinbaseUtxosError(selectedOutPoints)
    wallet.createSignedPsbtResult = Err(immatureCoinbaseError)

    service.transactionsData().test {
      wallet.initializeCalls.awaitItem()
      wallet.launchPeriodicSyncCalls.awaitItem()
      wallet.syncCalls.awaitItem()
      awaitUntil { it != null }

      service.createPsbtsForSendAmount(
        sendAmount = BitcoinTransactionSendAmount.SendAll,
        recipientAddress = someBitcoinAddress,
        selectedOutPoints = selectedOutPoints
      ).shouldBeErr(immatureCoinbaseError)
    }
  }
})
