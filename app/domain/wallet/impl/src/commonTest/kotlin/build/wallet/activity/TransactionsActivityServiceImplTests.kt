package build.wallet.activity

import app.cash.turbine.test
import build.wallet.account.AccountServiceFake
import build.wallet.balance.utils.MockPriceDataGenerator
import build.wallet.balance.utils.MockScenarioServiceImpl
import build.wallet.balance.utils.MockTransactionDataGenerator
import build.wallet.bitcoin.descriptor.BitcoinMultiSigDescriptorBuilderMock
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Incoming
import build.wallet.bitcoin.transactions.BitcoinTransaction.TransactionType.Outgoing
import build.wallet.bitcoin.transactions.BitcoinTransactionMock
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.wallet.SpendingWalletFake
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitcoin.wallet.SpendingWalletV2ProviderMock
import build.wallet.bitcoin.wallet.WatchingWalletMock
import build.wallet.bitcoin.wallet.WatchingWalletProviderMock
import build.wallet.bitcoin.wallet.watchingWalletIdentifier
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.KeyboxMock
import build.wallet.bitkey.spending.SpendingKeysetMock
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.recovery.LegacyRemoteKeyset
import build.wallet.f8e.recovery.ListKeysetsF8eClientMock
import build.wallet.f8e.recovery.ListKeysetsResponse
import build.wallet.f8e.recovery.PrivateMultisigRemoteKeyset
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagServiceFake
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.feature.flags.ExpectedTransactionsPhase2FeatureFlag
import build.wallet.feature.flags.setBdk2Enabled
import build.wallet.feature.setFlagValue
import build.wallet.ktor.result.HttpError
import build.wallet.money.BitcoinMoney
import build.wallet.money.currency.code.IsoCurrencyTextCode
import build.wallet.partnerships.*
import build.wallet.partnerships.PartnershipTransactionStatus.PENDING
import build.wallet.partnerships.PartnershipTransactionStatus.SUCCESS
import build.wallet.platform.config.AppVariant
import build.wallet.platform.random.UuidGeneratorFake
import build.wallet.store.KeyValueStoreFactoryFake
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.milliseconds

class TransactionsActivityServiceImplTests : FunSpec({

  val partnershipTransactionsService = PartnershipTransactionsServiceMock(
    clearCalls = turbines.create("clear calls"),
    syncCalls = turbines.create("sync calls"),
    createCalls = turbines.create("create calls"),
    fetchMostRecentCalls = turbines.create("fetch most recent calls"),
    updateRecentTransactionStatusCalls = turbines.create("update recent transaction status calls"),
    getCalls = turbines.create("get transaction by id calls")
  )
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val accountService = AccountServiceFake()
  val listKeysetsF8eClient = ListKeysetsF8eClientMock()
  val uuidGenerator = UuidGeneratorFake()

  val featureFlagDao = FeatureFlagDaoFake()
  val featureFlag = ExpectedTransactionsPhase2FeatureFlag(featureFlagDao)
  val bdk2FeatureFlag = Bdk2FeatureFlag(featureFlagDao)
  val featureFlagService = FeatureFlagServiceFake()
  val spendingWalletV2Provider = SpendingWalletV2ProviderMock()
  lateinit var service: TransactionsActivityServiceImpl
  lateinit var appScope: CoroutineScope

  // The active keyset's spending wallet, named by the keyset's local id.
  val wallet = SpendingWalletMock(
    turbines::create,
    identifier = FullAccountMock.keybox.activeSpendingKeyset.localId
  )
  val watchingWalletMock = WatchingWalletMock()
  val watchingWalletProvider = WatchingWalletProviderMock(watchingWalletMock)

  fun createMockScenarioService() =
    MockScenarioServiceImpl(
      appVariant = AppVariant.Development,
      keyValueStoreFactory = KeyValueStoreFactoryFake(),
      clock = Clock.System,
      mockTransactionDataGenerator = MockTransactionDataGenerator(Clock.System),
      mockPriceDataGenerator = MockPriceDataGenerator(Clock.System),
      coroutineScope = TestScope()
    )

  val partnershipTxWithMatch = PartnershipTransaction(
    id = PartnershipTransactionId("pending-partnership-with-match"),
    partnerInfo = PartnerInfo(
      partnerId = PartnerId("test-partner"),
      name = "test-partner-name",
      logoUrl = "test-partner-logo-url",
      logoBadgedUrl = "test-partner-logo-badged-url"
    ),
    context = "test-context",
    type = PartnershipTransactionType.PURCHASE,
    status = PENDING,
    cryptoAmount = 1.23,
    txid = "pending-bitcoin-with-txid-match",
    fiatAmount = 3.21,
    fiatCurrency = IsoCurrencyTextCode("USD"),
    paymentMethod = "test-payment-method",
    created = Instant.fromEpochMilliseconds(248),
    updated = Instant.fromEpochMilliseconds(842),
    sellWalletAddress = "test-sell-wallet-address",
    partnerTransactionUrl = "https://fake-partner.com/transaction/test-id"
  )

  val btcTxWithMatch = BitcoinTransactionMock(
    txid = "pending-bitcoin-with-txid-match",
    total = BitcoinMoney.sats(1000),
    transactionType = Outgoing,
    confirmationTime = null
  )

  val partnershipTxWithoutMatch = partnershipTxWithMatch.copy(
    id = PartnershipTransactionId("confirmed-partnership-with-backup-match"),
    txid = "not-a-match",
    cryptoAmount = 0.00001,
    status = SUCCESS,
    type = PartnershipTransactionType.SALE
  )

  val partnershipTxWithoutStatus = partnershipTxWithMatch.copy(
    id = PartnershipTransactionId("no-status-transaction"),
    txid = "no-status",
    cryptoAmount = 0.00001,
    status = null,
    type = PartnershipTransactionType.TRANSFER
  )

  beforeTest {
    listKeysetsF8eClient.reset()
    partnershipTransactionsService.reset()
    accountService.reset()
    bitcoinWalletService.reset()
    featureFlag.reset()
    bdk2FeatureFlag.reset()
    bdk2FeatureFlag.initializeFromDao()
    featureFlagService.flagsInitialized.value = true
    watchingWalletProvider.reset()
    spendingWalletV2Provider.reset()
    spendingWalletV2Provider.walletResult = Ok(SpendingWalletFake())

    bitcoinWalletService.spendingWallet.value = wallet
    bitcoinWalletService.setTransactions(
      listOf(btcTxWithMatch)
    )
    wallet.transactionsFlow.value = listOf(btcTxWithMatch)
    partnershipTransactionsService.transactions.value =
      listOf(partnershipTxWithoutMatch, partnershipTxWithMatch, partnershipTxWithoutStatus)

    featureFlag.setFlagValue(true)

    appScope = CoroutineScope(Job())
    service = TransactionsActivityServiceImpl(
      expectedTransactionsPhase2FeatureFlag = featureFlag,
      bdk2FeatureFlag = bdk2FeatureFlag,
      featureFlagService = featureFlagService,
      partnershipTransactionsService = partnershipTransactionsService,
      bitcoinWalletService = bitcoinWalletService,
      accountService = accountService,
      watchingWalletProvider = watchingWalletProvider,
      spendingWalletV2Provider = spendingWalletV2Provider,
      bitcoinMultiSigDescriptorBuilder = BitcoinMultiSigDescriptorBuilderMock(),
      listKeysetsF8eClient = listKeysetsF8eClient,
      appScope = appScope,
      mockScenarioService = createMockScenarioService(),
      uuidGenerator = uuidGenerator,
      inactiveWalletRetryDelay = 10.milliseconds,
      inactiveWalletMaxRetryDelay = 10.milliseconds
    )
  }

  afterTest {
    // The service loads inactive wallets in appScope. Cancel and join it so that work from
    // this test cannot read the next test's account and call the shared wallet providers.
    appScope.coroutineContext.job.cancelAndJoin()
  }

  test("sync") {
    service.sync()
    partnershipTransactionsService.syncCalls.awaitItem()
    wallet.syncCalls.awaitItem()
  }

  test("syncWithWideLookahead syncs the wallet with the wide window") {
    bitcoinWalletService.spendingWallet.value = wallet

    service.syncWithWideLookahead()

    partnershipTransactionsService.syncCalls.awaitItem()
    wallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.WideLookaheadSync)
  }

  test("executeWork populates transactions cache") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionsState.test {
      awaitUntil<TransactionsActivityState.Loaded>().transactions.shouldContainExactly(
        Transaction.PartnershipTransaction(
          details = partnershipTxWithMatch,
          bitcoinTransaction = btcTxWithMatch
        ),
        Transaction.PartnershipTransaction(
          details = partnershipTxWithoutMatch,
          bitcoinTransaction = null
        )
      )

      bitcoinWalletService.setTransactions(listOf())
      awaitUntil<TransactionsActivityState.Loaded>().transactions.shouldContainExactly(
        Transaction.PartnershipTransaction(
          details = partnershipTxWithMatch,
          bitcoinTransaction = null
        ),
        Transaction.PartnershipTransaction(
          details = partnershipTxWithoutMatch,
          bitcoinTransaction = null
        )
      )

      partnershipTransactionsService.transactions.value = listOf(partnershipTxWithMatch)
      awaitUntil<TransactionsActivityState.Loaded>().transactions.shouldContainExactly(
        Transaction.PartnershipTransaction(
          details = partnershipTxWithMatch,
          bitcoinTransaction = null
        )
      )
    }
  }

  test("transactionById returns a flow of single transaction") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionById(partnershipTxWithMatch.id.value).test {
      awaitUntil(
        Transaction.PartnershipTransaction(
          details = partnershipTxWithMatch,
          bitcoinTransaction = btcTxWithMatch
        )
      )
    }
  }

  test("transactionById returns null when transaction is not found") {
    createBackgroundScope().launch {
      service.executeWork()
    }

    service.transactionById("not-found").test {
      awaitItem().shouldBe(null)
    }
  }

  test("inactive wallets use legacy provider when BDK2 flag disabled") {
    val activeKeyset = FullAccountMock.keybox.activeSpendingKeyset
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )

    val accountWithInactiveKeyset =
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            activeSpendingKeyset = activeKeyset,
            keysets = listOf(activeKeyset, inactiveKeyset)
          )
      )

    accountService.setActiveAccount(accountWithInactiveKeyset)
    bdk2FeatureFlag.setBdk2Enabled(false)

    createBackgroundScope().launch { service.executeWork() }

    watchingWalletProvider.requestedDescriptors.test {
      val requestedDescriptors = awaitUntil { it.size == 1 }
      requestedDescriptors.first().identifier.shouldBe(inactiveKeyset.watchingWalletIdentifier)
    }

    spendingWalletV2Provider.requestedDescriptors.value.shouldBe(emptyList())
  }

  test("inactive wallets use V2 provider when BDK2 flag enabled") {
    val activeKeyset = FullAccountMock.keybox.activeSpendingKeyset
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )

    val accountWithInactiveKeyset =
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            activeSpendingKeyset = activeKeyset,
            keysets = listOf(activeKeyset, inactiveKeyset)
          )
      )

    accountService.setActiveAccount(accountWithInactiveKeyset)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    spendingWalletV2Provider.requestedDescriptors.test {
      val requestedDescriptors = awaitUntil { it.size == 1 }
      requestedDescriptors.first().identifier.shouldBe(inactiveKeyset.watchingWalletIdentifier)
    }

    watchingWalletProvider.requestedDescriptors.value.shouldBe(emptyList())
  }

  test("inactive wallets wait for feature flags to load before picking a provider") {
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            keysets = listOf(FullAccountMock.keybox.activeSpendingKeyset, inactiveKeyset)
          )
      )
    )
    // Until flags load at launch, the flag reads its default even if BDK2 is enabled.
    featureFlagService.flagsInitialized.value = false
    bdk2FeatureFlag.setBdk2Enabled(false)

    createBackgroundScope().launch { service.executeWork() }
    // The service is now blocked waiting for flags to load.
    featureFlagService.flagsInitialized.subscriptionCount.first { it > 0 }

    bdk2FeatureFlag.setBdk2Enabled(true)
    featureFlagService.flagsInitialized.value = true

    spendingWalletV2Provider.requestedDescriptors.test {
      awaitUntil { it.size == 1 }
    }
    watchingWalletProvider.requestedDescriptors.value.shouldBe(emptyList())
  }

  test("inactive wallets are full scanned") {
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            keysets = listOf(FullAccountMock.keybox.activeSpendingKeyset, inactiveKeyset)
          )
      )
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "inactive-wallet")
    inactiveWallet.transactionsFlow.value = emptyList()
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("inactive keyset transactions are each keyset's confirmed transactions, by f8e keyset id") {
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            keysets = listOf(FullAccountMock.keybox.activeSpendingKeyset, inactiveKeyset)
          )
      )
    )
    val confirmedTx = BitcoinTransactionMock(
      txid = "confirmed-tx",
      total = BitcoinMoney.sats(500),
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    val pendingTx = BitcoinTransactionMock(
      txid = "pending-tx",
      total = BitcoinMoney.sats(500),
      confirmationTime = null
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "keyed-inactive-wallet")
    inactiveWallet.transactionsFlow.value = listOf(confirmedTx, pendingTx)
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    service.inactiveKeysetTransactions.test {
      awaitItem().shouldBe(null)
      inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
      awaitItem().shouldBe(mapOf("inactive-keyset-server-id" to listOf(confirmedTx)))
    }
  }

  test("an account restored after launch gets its inactive keysets' transactions") {
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    val confirmedTx = BitcoinTransactionMock(
      txid = "confirmed-tx",
      total = BitcoinMoney.sats(500),
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "restored-inactive-wallet")
    inactiveWallet.transactionsFlow.value = listOf(confirmedTx)
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    service.inactiveKeysetTransactions.test {
      // Launch with no account.
      awaitItem().shouldBe(null)
      awaitItem().shouldBe(emptyMap())

      accountService.setActiveAccount(
        FullAccountMock.copy(
          keybox =
            KeyboxMock.copy(
              canUseKeyboxKeysets = true,
              keysets = listOf(FullAccountMock.keybox.activeSpendingKeyset, inactiveKeyset)
            )
        )
      )

      awaitItem().shouldBe(null)
      inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
      awaitItem().shouldBe(mapOf("inactive-keyset-server-id" to listOf(confirmedTx)))
    }
  }

  test("a keyset repair that keeps the active keyset gets the repaired keysets' transactions") {
    val activeKeyset = FullAccountMock.keybox.activeSpendingKeyset
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    val confirmedTx = BitcoinTransactionMock(
      txid = "confirmed-tx",
      total = BitcoinMoney.sats(500),
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "repaired-inactive-wallet")
    inactiveWallet.transactionsFlow.value = listOf(confirmedTx)
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)
    // A restored private wallet: f8e lists none of its keysets as legacy ones.
    listKeysetsF8eClient.result = Ok(
      ListKeysetsResponse(
        keysets = emptyList(),
        wrappedSsek = null,
        descriptorBackups = emptyList(),
        activeKeysetId = activeKeyset.f8eSpendingKeyset.keysetId
      )
    )
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox = KeyboxMock.copy(canUseKeyboxKeysets = false, keysets = listOf(activeKeyset))
      )
    )

    service.inactiveKeysetTransactions.test {
      awaitItem().shouldBe(null)
      awaitItem().shouldBe(emptyMap())

      // The repair adds the inactive keyset; the active keyset stays the same.
      accountService.setActiveAccount(
        FullAccountMock.copy(
          keybox =
            KeyboxMock.copy(
              canUseKeyboxKeysets = true,
              keysets = listOf(activeKeyset, inactiveKeyset)
            )
        )
      )

      awaitItem().shouldBe(null)
      inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
      awaitItem().shouldBe(mapOf("inactive-keyset-server-id" to listOf(confirmedTx)))
    }
  }

  test("active wallet activity loads before inactive wallets finish scanning") {
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            keysets = listOf(FullAccountMock.keybox.activeSpendingKeyset, inactiveKeyset)
          )
      )
    )
    // Publishes no transactions until the test sets them, like a wallet still scanning.
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "scanning-inactive-wallet")
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
    service.transactionsState.test {
      awaitUntil<TransactionsActivityState.Loaded>()
    }
    service.activeAndInactiveWalletTransactions.value.shouldBe(null)

    val inactiveTx = BitcoinTransactionMock(
      txid = "inactive-tx",
      total = BitcoinMoney.sats(500),
      transactionType = Outgoing,
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    inactiveWallet.transactionsFlow.value = listOf(inactiveTx)
    service.activeAndInactiveWalletTransactions.test {
      awaitUntil { transactions ->
        transactions?.any { it is Transaction.BitcoinWalletTransaction && it.details == inactiveTx } == true
      }
    }
  }

  test("the combined history is null again while a restored account's inactive wallets scan") {
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    // Publishes no transactions until the test sets them, like a wallet still scanning.
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "reloading-inactive-wallet")
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    service.activeAndInactiveWalletTransactions.test {
      // Launch with no account: the active wallet's transactions alone.
      awaitUntil { it != null }

      accountService.setActiveAccount(
        FullAccountMock.copy(
          keybox =
            KeyboxMock.copy(
              canUseKeyboxKeysets = true,
              keysets = listOf(FullAccountMock.keybox.activeSpendingKeyset, inactiveKeyset)
            )
        )
      )
      awaitUntil { it == null }
      inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)

      val inactiveTx = BitcoinTransactionMock(
        txid = "inactive-tx",
        total = BitcoinMoney.sats(500),
        transactionType = Outgoing,
        confirmationTime = Instant.fromEpochMilliseconds(100)
      )
      inactiveWallet.transactionsFlow.value = listOf(inactiveTx)
      awaitUntil { transactions ->
        transactions?.any { it is Transaction.BitcoinWalletTransaction && it.details == inactiveTx } == true
      }
    }
  }

  test("combined history picks up transactions an inactive wallet finds later") {
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            keysets = listOf(FullAccountMock.keybox.activeSpendingKeyset, inactiveKeyset)
          )
      )
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "late-deposit-inactive-wallet")
    inactiveWallet.transactionsFlow.value = emptyList()
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
    service.activeAndInactiveWalletTransactions.test {
      awaitUntil { it != null }
    }

    // Another reader of the same keyset, like the sweep check, scans it again and finds a deposit.
    val lateTx = BitcoinTransactionMock(
      txid = "late-inactive-tx",
      total = BitcoinMoney.sats(500),
      transactionType = Outgoing,
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    inactiveWallet.transactionsFlow.value = listOf(lateTx)
    service.activeAndInactiveWalletTransactions.test {
      awaitUntil { transactions ->
        transactions?.any { it is Transaction.BitcoinWalletTransaction && it.details == lateTx } == true
      }
    }
  }

  test("a failed inactive scan holds back combined history until a retry succeeds") {
    val inactiveKeyset =
      SpendingKeysetMock.copy(
        localId = "inactive-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(
            keysetId = "inactive-keyset-server-id"
          )
      )
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            keysets = listOf(FullAccountMock.keybox.activeSpendingKeyset, inactiveKeyset)
          )
      )
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "unscannable-inactive-wallet")
    inactiveWallet.fullScanResult = Err(Error("scan failed"))
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    // The scan fails and is retried. Activity loads, but combined history isn't published
    // without that wallet's transactions.
    inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
    inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
    service.transactionsState.test {
      awaitUntil<TransactionsActivityState.Loaded>()
    }
    service.activeAndInactiveWalletTransactions.value.shouldBe(null)

    val inactiveTx = BitcoinTransactionMock(
      txid = "inactive-tx",
      total = BitcoinMoney.sats(500),
      transactionType = Outgoing,
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    inactiveWallet.transactionsFlow.value = listOf(inactiveTx)
    inactiveWallet.fullScanResult = Ok(Unit)

    service.activeAndInactiveWalletTransactions.test {
      awaitUntil { transactions ->
        transactions?.any { it is Transaction.BitcoinWalletTransaction && it.details == inactiveTx } == true
      }
    }
    // How many retries failed before the scan succeeded depends on timing.
    inactiveWallet.syncCalls.cancelAndIgnoreRemainingEvents()
  }

  test("a failed keyset fetch holds back combined history until a retry succeeds") {
    val activeKeyset = FullAccountMock.keybox.activeSpendingKeyset
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = false,
            activeSpendingKeyset = activeKeyset,
            keysets = listOf(activeKeyset)
          )
      )
    )
    listKeysetsF8eClient.result = Err(HttpError.NetworkError(Throwable("offline")))

    createBackgroundScope().launch { service.executeWork() }

    service.transactionsState.test {
      awaitUntil<TransactionsActivityState.Loaded>()
    }
    service.activeAndInactiveWalletTransactions.value.shouldBe(null)
    watchingWalletProvider.requestedDescriptors.value.shouldBe(emptyList())

    listKeysetsF8eClient.result = Ok(
      ListKeysetsResponse(
        keysets = listOf(
          LegacyRemoteKeyset(
            keysetId = "inactive-keyset-server-id",
            networkType = activeKeyset.networkType.name,
            appDescriptor = activeKeyset.appKey.key.dpub,
            hardwareDescriptor = activeKeyset.hardwareKey.key.dpub,
            serverDescriptor = activeKeyset.f8eSpendingKeyset.spendingPublicKey.key.dpub
          )
        ),
        wrappedSsek = null,
        descriptorBackups = emptyList(),
        activeKeysetId = activeKeyset.f8eSpendingKeyset.keysetId
      )
    )

    service.activeAndInactiveWalletTransactions.test {
      awaitUntil { it != null }
    }
    watchingWalletProvider.requestedDescriptors.value.single().identifier
      .shouldBe("WatchingWallet inactive-keyset-server-id")
  }

  test("remote keysets with PrivateMultisigRemoteKeyset are filtered without error") {
    val activeKeyset = FullAccountMock.keybox.activeSpendingKeyset
    val accountWithoutLocalKeysets =
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = false,
            activeSpendingKeyset = activeKeyset,
            keysets = listOf(activeKeyset)
          )
      )

    val legacyKeyset = LegacyRemoteKeyset(
      keysetId = "legacy-keyset-id",
      networkType = activeKeyset.networkType.name,
      appDescriptor = activeKeyset.appKey.key.dpub,
      hardwareDescriptor = activeKeyset.hardwareKey.key.dpub,
      serverDescriptor = activeKeyset.f8eSpendingKeyset.spendingPublicKey.key.dpub
    )

    val privateKeyset = PrivateMultisigRemoteKeyset(
      keysetId = "private-orphaned-keyset",
      networkType = "SIGNET",
      appPublicKey = "app-pub",
      hardwarePublicKey = "hw-pub",
      serverPublicKey = "server-pub"
    )

    listKeysetsF8eClient.result = com.github.michaelbull.result.Ok(
      build.wallet.f8e.recovery.ListKeysetsResponse(
        keysets = listOf(legacyKeyset, privateKeyset),
        wrappedSsek = null,
        descriptorBackups = emptyList(),
        activeKeysetId = activeKeyset.f8eSpendingKeyset.keysetId
      )
    )

    accountService.setActiveAccount(accountWithoutLocalKeysets)

    createBackgroundScope().launch { service.executeWork() }

    // The service should proceed without crashing — the private keyset is filtered out
    watchingWalletProvider.requestedDescriptors.test {
      awaitUntil { it.isNotEmpty() }
    }
  }

  test("after a keyset switch, combined history waits for the new keyset's wallet") {
    val oldKeyset =
      SpendingKeysetMock.copy(
        localId = "switched-from-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(keysetId = "old-keyset-server-id")
      )
    val newKeyset = FullAccountMock.keybox.activeSpendingKeyset
    val oldTx = BitcoinTransactionMock(
      txid = "old-keyset-tx",
      total = BitcoinMoney.sats(500),
      transactionType = Outgoing,
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    val newTx = BitcoinTransactionMock(
      txid = "new-keyset-tx",
      total = BitcoinMoney.sats(400),
      transactionType = Incoming,
      confirmationTime = Instant.fromEpochMilliseconds(200)
    )
    // The account has switched to the new keyset, but the spending wallet is still the old
    // keyset's, like a replacement that hasn't finished yet.
    val oldKeysetWallet = SpendingWalletMock(turbines::create, identifier = oldKeyset.localId)
    oldKeysetWallet.transactionsFlow.value = listOf(oldTx)
    bitcoinWalletService.spendingWallet.value = oldKeysetWallet
    bitcoinWalletService.setTransactions(listOf(oldTx))
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            keysets = listOf(oldKeyset, newKeyset)
          )
      )
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "switched-from-inactive-wallet")
    inactiveWallet.transactionsFlow.value = listOf(oldTx)
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
    service.inactiveKeysetTransactions.test {
      awaitUntil { it?.get("old-keyset-server-id") == listOf(oldTx) }
    }
    service.activeAndInactiveWalletTransactions.test {
      awaitItem().shouldBe(null)

      // The new keyset's wallet is in place but hasn't loaded its transactions.
      wallet.transactionsFlow.value = null
      bitcoinWalletService.spendingWallet.value = wallet
      expectNoEvents()

      wallet.transactionsFlow.value = listOf(newTx)
      awaitItem().walletTransactions().shouldBe(
        listOf(
          Transaction.BitcoinWalletTransaction(details = newTx),
          Transaction.BitcoinWalletTransaction(details = oldTx)
        )
      )
    }
  }

  test("after a keyset switch, combined history waits for the new account's inactive wallets") {
    val oldKeyset =
      SpendingKeysetMock.copy(
        localId = "reloaded-old-keyset-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(keysetId = "old-keyset-server-id")
      )
    val newKeyset = FullAccountMock.keybox.activeSpendingKeyset
    val oldTx = BitcoinTransactionMock(
      txid = "old-keyset-tx",
      total = BitcoinMoney.sats(500),
      transactionType = Outgoing,
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    val newTx = BitcoinTransactionMock(
      txid = "new-keyset-tx",
      total = BitcoinMoney.sats(400),
      transactionType = Incoming,
      confirmationTime = Instant.fromEpochMilliseconds(200)
    )
    // Holds back the new account's inactive wallets, which wait for flags before they load. The
    // old account has none, so it doesn't wait.
    featureFlagService.flagsInitialized.value = false
    val oldKeysetWallet = SpendingWalletMock(turbines::create, identifier = oldKeyset.localId)
    oldKeysetWallet.transactionsFlow.value = listOf(oldTx)
    bitcoinWalletService.spendingWallet.value = oldKeysetWallet
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            activeSpendingKeyset = oldKeyset,
            keysets = listOf(oldKeyset)
          )
      )
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "reloaded-inactive-wallet")
    inactiveWallet.transactionsFlow.value = listOf(oldTx)
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    service.activeAndInactiveWalletTransactions.test {
      awaitUntil { it != null }.walletTransactions().shouldBe(listOf(Transaction.BitcoinWalletTransaction(details = oldTx)))

      // The new keyset's wallet loads right away, before its inactive wallets do.
      wallet.transactionsFlow.value = listOf(newTx)
      accountService.setActiveAccount(
        FullAccountMock.copy(
          keybox =
            KeyboxMock.copy(
              canUseKeyboxKeysets = true,
              keysets = listOf(oldKeyset, newKeyset)
            )
        )
      )
      bitcoinWalletService.spendingWallet.value = wallet
      awaitItem().shouldBe(null)
      expectNoEvents()

      featureFlagService.flagsInitialized.value = true
      awaitItem().walletTransactions().shouldBe(
        listOf(
          Transaction.BitcoinWalletTransaction(details = newTx),
          Transaction.BitcoinWalletTransaction(details = oldTx)
        )
      )
    }
    inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
  }

  test("combined history includes a loaded new keyset with no transactions") {
    val oldKeyset =
      SpendingKeysetMock.copy(
        localId = "empty-new-keyset-old-id",
        f8eSpendingKeyset =
          SpendingKeysetMock.f8eSpendingKeyset.copy(keysetId = "old-keyset-server-id")
      )
    val oldTx = BitcoinTransactionMock(
      txid = "old-keyset-tx",
      total = BitcoinMoney.sats(500),
      transactionType = Outgoing,
      confirmationTime = Instant.fromEpochMilliseconds(100)
    )
    wallet.transactionsFlow.value = emptyList()
    bitcoinWalletService.setTransactions(emptyList())
    accountService.setActiveAccount(
      FullAccountMock.copy(
        keybox =
          KeyboxMock.copy(
            canUseKeyboxKeysets = true,
            keysets = listOf(oldKeyset, FullAccountMock.keybox.activeSpendingKeyset)
          )
      )
    )
    val inactiveWallet = SpendingWalletMock(turbines::create, identifier = "empty-new-keyset-inactive-wallet")
    inactiveWallet.transactionsFlow.value = listOf(oldTx)
    spendingWalletV2Provider.walletResult = Ok(inactiveWallet)
    bdk2FeatureFlag.setBdk2Enabled(true)

    createBackgroundScope().launch { service.executeWork() }

    inactiveWallet.syncCalls.awaitItem().shouldBe(SpendingWalletMock.FullScan)
    service.activeAndInactiveWalletTransactions.test {
      awaitUntil { it != null }.walletTransactions().shouldBe(listOf(Transaction.BitcoinWalletTransaction(details = oldTx)))
    }
  }
})

/** The bitcoin wallet entries in a combined history, without the partnership ones merged in. */
private fun List<Transaction>?.walletTransactions() =
  this?.filterIsInstance<Transaction.BitcoinWalletTransaction>()
