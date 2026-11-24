@file:OptIn(DelicateCoroutinesApi::class)

package build.wallet.limit

import app.cash.turbine.test
import bitkey.verification.FakeTxVerificationApproval
import bitkey.verification.VerificationRequiredError
import build.wallet.account.AccountServiceFake
import build.wallet.account.AccountStatus.ActiveAccount
import build.wallet.account.AccountStatus.OnboardingAccount
import build.wallet.analytics.events.EventTrackerMock
import build.wallet.analytics.events.TrackedAction
import build.wallet.analytics.v1.Action.ACTION_APP_MOBILE_TRANSACTIONS_DISABLED
import build.wallet.analytics.v1.Action.ACTION_APP_MOBILE_TRANSACTIONS_ENABLED
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.balance.BitcoinBalanceFake
import build.wallet.bitcoin.metadata.FrozenOutPointsReaderFake
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.BitcoinWalletServiceFake
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitcoin.transactions.PsbtMock
import build.wallet.bitcoin.transactions.TransactionsDataMock
import build.wallet.bitcoin.utxo.Utxos
import build.wallet.bitcoin.wallet.SpendingWalletMock
import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.LiteAccountMock
import build.wallet.bitkey.keybox.PrivateAccountMock
import build.wallet.bitkey.keybox.withNewSpendingKeyset
import build.wallet.chaincode.delegation.ChaincodeDelegationError
import build.wallet.chaincode.delegation.ChaincodeDelegationTweakServiceFake
import build.wallet.changecommitment.ChangeCommitmentEnrollmentError
import build.wallet.changecommitment.ChangeCommitmentEnrollmentServiceFake
import build.wallet.changecommitment.ChangeCommitmentSigningServiceFake
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.awaitNoEvents
import build.wallet.coroutines.turbine.awaitUntil
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.auth.HwFactorProofOfPossession
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.f8e.mobilepay.MobilePayChangeCommitmentError
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClientMock
import build.wallet.f8e.mobilepay.MobilePaySpendingLimitF8eClientMock
import build.wallet.f8e.mobilepay.isServerSigned
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.feature.flags.ChangeCommitmentEnrollmentFeatureFlag
import build.wallet.feature.flags.ChangeCommitmentSigningFeatureFlag
import build.wallet.ktor.result.HttpError
import build.wallet.limit.MobilePayData.MobilePayEnabledData
import build.wallet.limit.MobilePayStatus.MobilePayDisabled
import build.wallet.limit.MobilePayStatus.MobilePayEnabled
import build.wallet.logging.LogWriterMock
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney.Companion.eur
import build.wallet.money.FiatMoney.Companion.usd
import build.wallet.money.currency.EUR
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryFake
import build.wallet.money.exchange.CurrencyConverterFake
import build.wallet.money.exchange.ExchangeRateServiceFake
import build.wallet.money.exchange.USDtoBTC
import build.wallet.platform.app.AppSessionManagerFake
import build.wallet.platform.settings.Locale
import build.wallet.testing.shouldBeOk
import co.touchlab.kermit.Severity
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.getError
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.datetime.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import co.touchlab.kermit.Logger as KermitLogger

class MobilePayServiceImplTests : FunSpec({
  val commitmentSigning = ChangeCommitmentSigningServiceFake()
  val enrollmentService = ChangeCommitmentEnrollmentServiceFake()
  val eventTracker = EventTrackerMock(turbines::create)
  val spendingLimitDao = SpendingLimitDaoFake()
  val spendingLimitF8eClient = MobilePaySpendingLimitF8eClientMock()
  val mobilePayStatusProvider = MobilePayStatusRepositoryMock(turbines::create)
  val bitcoinWalletService = BitcoinWalletServiceFake()
  val appSessionManager = AppSessionManagerFake()
  val fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryFake()
  val accountService = AccountServiceFake()
  val currencyConverter = CurrencyConverterFake()
  val mobilePaySigningF8eClient = MobilePaySigningF8eClientMock(turbines::create)
  val exchangeRateService = ExchangeRateServiceFake()
  val featureFlagDao = FeatureFlagDaoFake()
  val signingFlag = ChangeCommitmentSigningFeatureFlag(featureFlagDao)
  val commitmentFlag = ChangeCommitmentEnrollmentFeatureFlag(featureFlagDao)
  val chaincodeDelegationTweakService = ChaincodeDelegationTweakServiceFake()
  val frozenOutPointsReader = FrozenOutPointsReaderFake()
  val bdk2Flag = Bdk2FeatureFlag(featureFlagDao)
  val spendingWallet = SpendingWalletMock(turbines::create)
  val syncFrequency = 100.milliseconds

  val mobilePayBalance = MobilePayBalance(
    spent = BitcoinMoney.zero(),
    available = BitcoinMoney.btc(1.0),
    limit = SpendingLimitMock
  )

  val mobilePayEnabled = MobilePayEnabled(
    activeSpendingLimit = SpendingLimitMock,
    balance = mobilePayBalance
  )

  val mobilePayDataEnabled = MobilePayEnabledData(
    activeSpendingLimit = mobilePayEnabled.activeSpendingLimit,
    remainingBitcoinSpendingAmount = BitcoinMoney.btc(1.0),
    remainingFiatSpendingAmount = usd(100),
    spentBitcoinAmount = BitcoinMoney.zero(),
    spentFiatAmount = usd(0)
  )

  lateinit var mobilePayService: MobilePayServiceImpl

  beforeTest {
    enrollmentService.reset()
    commitmentSigning.reset()
    spendingLimitDao.reset()
    spendingLimitF8eClient.reset()
    appSessionManager.reset()
    bitcoinWalletService.reset()
    mobilePayStatusProvider.reset()
    accountService.reset()
    accountService.setActiveAccount(FullAccountMock)
    currencyConverter.reset()
    fiatCurrencyPreferenceRepository.reset()
    mobilePaySigningF8eClient.reset()
    exchangeRateService.reset()
    featureFlagDao.reset()
    commitmentFlag.setFlagValue(BooleanFlag(false))
    signingFlag.setFlagValue(BooleanFlag(true))
    chaincodeDelegationTweakService.reset()
    frozenOutPointsReader.reset()
    bdk2Flag.setFlagValue(BooleanFlag(true))
    bdk2Flag.initializeFromDao()
    spendingWallet.reset()

    mobilePayService = MobilePayServiceImpl(
      changeCommitmentEnrollmentService = enrollmentService,
      changeCommitmentSigningService = commitmentSigning,
      changeCommitmentEnrollmentFeatureFlag = commitmentFlag,
      changeCommitmentSigningFeatureFlag = signingFlag,
      eventTracker = eventTracker,
      spendingLimitDao = spendingLimitDao,
      spendingLimitF8eClient = spendingLimitF8eClient,
      mobilePayStatusRepository = mobilePayStatusProvider,
      appSessionManager = appSessionManager,
      bitcoinWalletService = bitcoinWalletService,
      accountService = accountService,
      currencyConverter = currencyConverter,
      fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
      mobilePaySigningF8eClient = mobilePaySigningF8eClient,
      mobilePaySyncFrequency = MobilePaySyncFrequency(syncFrequency),
      exchangeRateService = exchangeRateService,
      chaincodeDelegationTweakService = chaincodeDelegationTweakService,
      frozenOutPointsReader = frozenOutPointsReader,
      bdk2FeatureFlag = bdk2Flag
    )
  }

  val proof = PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession(""))

  listOf(false, true).forEach { enrolled ->
    test("signing rollback bypasses proof signing and recovery with enrolled=$enrolled") {
      signingFlag.setFlagValue(BooleanFlag(false))
      commitmentFlag.setFlagValue(BooleanFlag(true))
      val keyset = PrivateAccountMock.keybox.activeSpendingKeyset
      val metadata = ChangeCommitment(
        "ab".repeat(32), 0, 8, 1, Instant.parse("2026-10-08T00:00:00Z")
      )
      val rollbackAccount = PrivateAccountMock.copy(
        keybox = PrivateAccountMock.keybox.withNewSpendingKeyset(
          keyset.copy(f8eSpendingKeyset = keyset.f8eSpendingKeyset.copy(
            changeCommitment = metadata.takeIf { enrolled }
          ))
        )
      )
      accountService.setActiveAccount(rollbackAccount)
      val failure = MobilePayChangeCommitmentError.CommitmentRequired
      mobilePaySigningF8eClient.signWithSpecificKeysetResult = Err(failure)
      mobilePayService.signPsbtWithMobilePay(PsbtMock, FakeTxVerificationApproval) shouldBe
        Err(failure)
      mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem() shouldBe
        (chaincodeDelegationTweakService.psbtMock to FakeTxVerificationApproval)
      commitmentSigning.psbts shouldBe emptyList()
      commitmentSigning.unprovedPsbts shouldBe emptyList()
      accountService.accountState.value shouldBe Ok(ActiveAccount(rollbackAccount))
    }
  }

  test("server index limit rejection is terminal without enrollment or a signing retry") {
    val error = MobilePayChangeCommitmentError.IndexLimitExceeded
    mobilePaySigningF8eClient.signWithSpecificKeysetResult = Err(error)
    mobilePayService.signPsbtWithMobilePay(PsbtMock, null) shouldBe Err(error)
    mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem() shouldBe (PsbtMock to null)
    enrollmentService.calls shouldBe 0
    // A retry leaves an unconsumed network call and fails the turbine test scope.
  }

  test("unenrolled private send delegates its first request and recovery to one coordinator") {
    accountService.setActiveAccount(PrivateAccountMock)
    mobilePayService.signPsbtWithMobilePay(PsbtMock, FakeTxVerificationApproval) shouldBe Ok(PsbtMock)
    commitmentSigning.psbts shouldBe emptyList()
    commitmentSigning.unprovedPsbts shouldBe listOf(PsbtMock)
    // Any direct network call would leave an unconsumed turbine event.
  }

  test("unenrolled private send preserves terminal coordinator failure") {
    accountService.setActiveAccount(PrivateAccountMock)
    commitmentSigning.result = Err(MobilePayChangeCommitmentError.IndexLimitExceeded)
    mobilePayService.signPsbtWithMobilePay(PsbtMock, null) shouldBe
      Err(MobilePayChangeCommitmentError.IndexLimitExceeded)
    commitmentSigning.unprovedPsbts shouldBe listOf(PsbtMock)
  }

  test("private send through commitment signing leaves reserving change to that service") {
    bitcoinWalletService.spendingWallet.value = spendingWallet
    accountService.setActiveAccount(PrivateAccountMock)

    mobilePayService.signPsbtWithMobilePay(PsbtMock, null).shouldBeOk()

    commitmentSigning.unprovedPsbts shouldBe listOf(PsbtMock)
    // It reserves just before each F8e request, so a failure before then costs no change index.
    spendingWallet.reservedChange.shouldBeEmpty()
  }

  test("registered private wallets keep proving with enrollment off but cannot register") {
    val keyset = PrivateAccountMock.keybox.activeSpendingKeyset
    val registered = keyset.copy(f8eSpendingKeyset = keyset.f8eSpendingKeyset.copy(
      changeCommitment = ChangeCommitment(
        "ab".repeat(32), 0, 8, 1, Instant.parse("2026-10-08T00:00:00Z")
      )
    ))
    accountService.setActiveAccount(
      PrivateAccountMock.copy(keybox = PrivateAccountMock.keybox.withNewSpendingKeyset(registered))
    )
    mobilePayService.signPsbtWithMobilePay(
      PsbtMock, null,
      authorizeChangeCommitment = { error("Flag off must not pass authorization") }
    ) shouldBe Ok(PsbtMock)
    commitmentSigning.psbts shouldBe listOf(PsbtMock)
    commitmentSigning.authorizationAvailable shouldBe listOf(false)
  }

  test("enrollment on passes explicit authorizer to private proof signing") {
    accountService.setActiveAccount(PrivateAccountMock)
    commitmentFlag.setFlagValue(BooleanFlag(true))
    mobilePayService.signPsbtWithMobilePay(
      PsbtMock, null, authorizeChangeCommitment = { error("fake does not authorize") }
    ) shouldBe Ok(PsbtMock)
    commitmentSigning.authorizationAvailable shouldBe listOf(true)
  }

  test("legacy signing ignores the commitment gate") {
    commitmentFlag.setFlagValue(BooleanFlag(true))
    mobilePayService.signPsbtWithMobilePay(PsbtMock, null).shouldBeOk()
    mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem() shouldBe (PsbtMock to null)
    commitmentSigning.psbts shouldBe emptyList()
  }

  test("pending enrollment blocks limit changes but signing delegates remediation") {
    accountService.setActiveAccount(PrivateAccountMock)
    enrollmentService.pending.value = Ok(true)
    mobilePayService.setLimit(SpendingLimitMock, proof, Locale("en-US")) shouldBe
      Err(ChangeCommitmentEnrollmentError.EnrollmentRequired)
    commitmentFlag.setFlagValue(BooleanFlag(true))
    mobilePayService.signPsbtWithMobilePay(PsbtMock, null) shouldBe Ok(PsbtMock)
    commitmentSigning.psbts shouldBe listOf(PsbtMock)
    // Unconsumed network/analytics turbines fail this test if either operation has side effects.
  }

  test("executeWork refreshes mobile pay status when transactions are loaded") {
    // Use a larger sync frequency here to ensure we only capture the initial refresh call
    // and not any periodic syncs, otherwise this test can become flaky.
    val testSyncFrequency = 10.seconds
    val testService = MobilePayServiceImpl(
      changeCommitmentEnrollmentService = enrollmentService,
      changeCommitmentSigningService = commitmentSigning,
      changeCommitmentEnrollmentFeatureFlag = commitmentFlag,
      changeCommitmentSigningFeatureFlag = signingFlag,
      eventTracker = eventTracker,
      spendingLimitDao = spendingLimitDao,
      spendingLimitF8eClient = spendingLimitF8eClient,
      mobilePayStatusRepository = mobilePayStatusProvider,
      appSessionManager = appSessionManager,
      bitcoinWalletService = bitcoinWalletService,
      accountService = accountService,
      currencyConverter = currencyConverter,
      fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
      mobilePaySigningF8eClient = mobilePaySigningF8eClient,
      mobilePaySyncFrequency = MobilePaySyncFrequency(testSyncFrequency),
      exchangeRateService = exchangeRateService,
      chaincodeDelegationTweakService = chaincodeDelegationTweakService,
      frozenOutPointsReader = frozenOutPointsReader,
      bdk2FeatureFlag = bdk2Flag
    )

    createBackgroundScope().launch {
      testService.executeWork()
    }

    mobilePayStatusProvider.refreshStatusCalls.awaitNoEvents(1.milliseconds)

    bitcoinWalletService.transactionsData.value = TransactionsDataMock
    mobilePayStatusProvider.refreshStatusCalls.awaitItem()
  }

  test("executeWork periodically refreshes mobile pay status") {
    bitcoinWalletService.transactionsData.value = TransactionsDataMock

    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }

    mobilePayStatusProvider.refreshStatusCalls.awaitItem()
    mobilePayStatusProvider.refreshStatusCalls.expectNoEvents()

    mobilePayStatusProvider.refreshStatusCalls.awaitItem()
  }

  test("executeWork periodic sync does not refresh if app is backgrounded") {
    appSessionManager.appDidEnterBackground()
    bitcoinWalletService.transactionsData.value = TransactionsDataMock

    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }

    mobilePayStatusProvider.refreshStatusCalls.awaitNoEvents(syncFrequency)

    appSessionManager.appDidEnterForeground()
    mobilePayStatusProvider.refreshStatusCalls.awaitItem()
  }

  test("enable mobile pay by setting the limit for the first time") {
    mobilePayService.setLimit(SpendingLimitMock, proof, Locale("en-US")).shouldBeOk()

    // verify that the active spending limit was set
    spendingLimitDao.activeSpendingLimit().firstOrNull().shouldBe(SpendingLimitMock)
    // verify most recent active spending limit
    spendingLimitDao.mostRecentSpendingLimit().shouldBeOk(SpendingLimitMock)

    eventTracker.eventCalls.awaitItem().shouldBe(
      TrackedAction(ACTION_APP_MOBILE_TRANSACTIONS_ENABLED)
    )
  }

  test("set the same limit again") {
    // prepopulate database
    spendingLimitDao.saveAndSetSpendingLimit(SpendingLimitMock)

    mobilePayService.setLimit(SpendingLimitMock, proof, Locale("en-US")).shouldBeOk()

    // verify that the active spending limit was updated
    spendingLimitDao.activeSpendingLimit().firstOrNull().shouldBe(SpendingLimitMock)
    // verify most recent active spending limit
    spendingLimitDao.mostRecentSpendingLimit().shouldBeOk(SpendingLimitMock)

    eventTracker.eventCalls.awaitItem().shouldBe(
      TrackedAction(ACTION_APP_MOBILE_TRANSACTIONS_ENABLED)
    )
  }

  listOf(
    Triple("offline", HttpError.NetworkError(Error("offline")), Severity.Info),
    Triple("unexpected", HttpError.UnhandledException(Error("unexpected")), Severity.Error),
    Triple("policy rejection", MobilePayChangeCommitmentError.CommitmentRequired, Severity.Error)
  ).forEach { (description, failure, severity) ->
    test("setting a limit logs $description at $severity and preserves the previous limit") {
      spendingLimitDao.saveAndSetSpendingLimit(SpendingLimitMock)
      spendingLimitF8eClient.setSpendingLimitResult = Err(failure)
      val logWriter = LogWriterMock()
      val previousWriters = KermitLogger.config.logWriterList
      KermitLogger.addLogWriter(logWriter)
      try {
        mobilePayService.setLimit(SpendingLimitMock2, proof, Locale("en-US"))
          .getError().shouldBe(failure)

        val log = logWriter.logs.single { it.throwable === failure }
        log.severity.shouldBe(severity)
        spendingLimitDao.activeSpendingLimit().firstOrNull().shouldBe(SpendingLimitMock)
        eventTracker.eventCalls.expectNoEvents()
      } finally {
        KermitLogger.setLogWriters(previousWriters)
      }
    }
  }

  test("update mobile pay limit") {
    // prepopulate database
    spendingLimitDao.saveAndSetSpendingLimit(SpendingLimitMock)

    mobilePayService.setLimit(SpendingLimitMock2, proof, Locale("en-US")).shouldBeOk()

    // verify that the active spending limit was updated
    spendingLimitDao.activeSpendingLimit().firstOrNull().shouldBe(SpendingLimitMock2)
    // verify most recent active spending limit
    spendingLimitDao.mostRecentSpendingLimit().shouldBeOk(SpendingLimitMock2)

    eventTracker.eventCalls.awaitItem().shouldBe(
      TrackedAction(ACTION_APP_MOBILE_TRANSACTIONS_ENABLED)
    )
  }

  test("disable mobile pay when it's enabled") {
    // prepopulate database
    spendingLimitDao.saveAndSetSpendingLimit(SpendingLimitMock)

    mobilePayService.disable().shouldBeOk()

    // verify that the active spending limit was cleared
    spendingLimitDao.activeSpendingLimit().firstOrNull().shouldBe(null)
    // verify most recent active spending limit
    spendingLimitDao.mostRecentSpendingLimit().shouldBeOk(SpendingLimitMock)

    eventTracker.eventCalls.awaitItem().shouldBe(
      TrackedAction(ACTION_APP_MOBILE_TRANSACTIONS_DISABLED)
    )
  }

  /**
   * Test that mobile pay is disabled when it's already disabled (there is no active spending limit).
   * This is an edge case that should not be reproducible in UI, but is tested for completeness.
   */
  test("disable mobile pay when it's disabled") {
    mobilePayService.disable().shouldBeOk()

    // verify that the active spending limit was cleared
    spendingLimitDao.activeSpendingLimit().firstOrNull().shouldBe(null)
    // verify most recent active spending limit
    spendingLimitDao.mostRecentSpendingLimit().shouldBeOk(null)

    eventTracker.eventCalls.awaitItem().shouldBe(
      TrackedAction(ACTION_APP_MOBILE_TRANSACTIONS_DISABLED)
    )
  }

  test("enable and then disable mobile pay") {
    // setup
    mobilePayService.setLimit(SpendingLimitMock, proof, Locale("en-US")).shouldBeOk()
    eventTracker.eventCalls.awaitItem().shouldBe(
      TrackedAction(ACTION_APP_MOBILE_TRANSACTIONS_ENABLED)
    )

    mobilePayService.disable().shouldBeOk()

    // verify that the active spending limit was cleared
    spendingLimitDao.activeSpendingLimit().firstOrNull().shouldBe(null)
    // verify most recent active spending limit
    spendingLimitDao.mostRecentSpendingLimit().shouldBeOk(SpendingLimitMock)

    eventTracker.eventCalls.awaitItem().shouldBe(
      TrackedAction(ACTION_APP_MOBILE_TRANSACTIONS_DISABLED)
    )
  }

  test("mobilePayData defaults to null") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }

    mobilePayService.mobilePayData.test {
      awaitItem().shouldBeNull()
    }
  }

  test("mobilePayData is null if not an active full account") {
    accountService.clear()
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    mobilePayStatusProvider.status.value = mobilePayEnabled

    mobilePayService.mobilePayData.test {
      awaitItem().shouldBeNull()

      accountService.accountState.value = Ok(ActiveAccount(LiteAccountMock))
      awaitNoEvents(syncFrequency)

      accountService.accountState.value = Ok(OnboardingAccount(FullAccountMock))
      awaitNoEvents(syncFrequency)

      accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
      awaitUntil(mobilePayDataEnabled)

      accountService.accountState.value = Ok(OnboardingAccount(FullAccountMock))
      awaitItem().shouldBeNull()
    }
  }

  test("mobilePayData updates if currency preference changes") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
    mobilePayStatusProvider.status.value = mobilePayEnabled

    mobilePayService.mobilePayData.test {
      awaitUntil(mobilePayDataEnabled)

      fiatCurrencyPreferenceRepository.fiatCurrencyPreference.value = EUR
      awaitItem().shouldBe(
        mobilePayDataEnabled.copy(
          activeSpendingLimit = mobilePayEnabled.activeSpendingLimit.copy(
            // 900 because our fake currency conversion multiplies by 3, and we're starting with a fiat
            // limit of 100, converting it to BTC (300), then converting to euro (900).
            amount = eur(900)
          ),
          remainingFiatSpendingAmount = eur(900),
          spentFiatAmount = eur(0)
        )
      )
    }
  }

  test("mobilePayData updates if exchange rates change") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
    val enabled = mobilePayEnabled.copy(
      activeSpendingLimit = SpendingLimitMock(usd(dollars = 600.0)),
      balance = mobilePayBalance.copy(
        spent = BitcoinMoney.btc(0.5),
        limit = SpendingLimitMock(usd(dollars = 600.0))
      )
    )
    val enabledData = mobilePayDataEnabled.copy(
      activeSpendingLimit = enabled.activeSpendingLimit,
      spentBitcoinAmount = enabled.balance!!.spent,
      spentFiatAmount = usd(dollars = 1.5),
      remainingFiatSpendingAmount = usd(300)
    )
    mobilePayStatusProvider.status.value = enabled

    mobilePayService.mobilePayData.test {
      awaitUntil(enabledData)

      // Update the exchange rate
      currencyConverter.conversionRate = 5.0
      // This exchange rate isn't used due to fakes, but changing it should trigger a recalculation.
      exchangeRateService.exchangeRates.value = listOf(USDtoBTC(0.05))
      awaitItem().shouldBe(
        enabledData.copy(
          spentFiatAmount = usd(dollars = 2.5),
          remainingFiatSpendingAmount = usd(500)
        )
      )
    }
  }

  test("mobilePayData updates if underlying mobile pay status changes") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
    mobilePayStatusProvider.status.value = mobilePayEnabled

    mobilePayService.mobilePayData.test {
      awaitUntil(mobilePayDataEnabled)

      mobilePayStatusProvider.status.value =
        MobilePayDisabled(mostRecentSpendingLimit = SpendingLimitMock)
      awaitItem().shouldBe(MobilePayDisabledDataMock)
    }
  }

  test("mobilePayData correctly calculates remainingFiatSpendingAmount") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))

    currencyConverter.conversionRate = 3.0 // 1 btc == 3 dollars
    val mobilePayEnabledWithSpentBtc = MobilePayEnabled(
      activeSpendingLimit = SpendingLimitMock(usd(dollars = 6.0)),
      balance = MobilePayBalance(
        spent = BitcoinMoney.btc(0.5), // spent $1.5
        available = BitcoinMoney.btc(1.5), // $4.5 available
        limit = SpendingLimitMock(usd(dollars = 6.0)) // 6 usd limit
      )
    )
    mobilePayStatusProvider.status.value = mobilePayEnabledWithSpentBtc

    mobilePayService.mobilePayData.test {
      awaitUntil(
        MobilePayEnabledData(
          activeSpendingLimit = mobilePayEnabledWithSpentBtc.activeSpendingLimit,
          remainingBitcoinSpendingAmount = mobilePayEnabledWithSpentBtc.balance!!.available,
          remainingFiatSpendingAmount = usd(dollars = 4.5),
          spentBitcoinAmount = mobilePayEnabledWithSpentBtc.balance.spent,
          spentFiatAmount = usd(dollars = 1.5)
        )
      )
    }
  }

  test("spent = 0 sats renders spentFiatAmount = 0 regardless of exchange rate") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))

    currencyConverter.conversionRate = 7.123 // arbitrary non-integer rate
    val enabled = mobilePayEnabled.copy(
      activeSpendingLimit = SpendingLimitMock(usd(dollars = 6.0)),
      balance = MobilePayBalance(
        spent = BitcoinMoney.zero(),
        available = BitcoinMoney.btc(1.0),
        limit = SpendingLimitMock(usd(dollars = 6.0))
      )
    )
    mobilePayStatusProvider.status.value = enabled

    mobilePayService.mobilePayData.test {
      awaitUntil(
        MobilePayEnabledData(
          activeSpendingLimit = enabled.activeSpendingLimit,
          remainingBitcoinSpendingAmount = enabled.balance!!.available,
          remainingFiatSpendingAmount = usd(dollars = 6.0),
          spentBitcoinAmount = BitcoinMoney.zero(),
          // 0 sats at any rate is $0 mechanically.
          spentFiatAmount = usd(dollars = 0.0)
        )
      )
    }
  }

  test("remainingFiatSpendingAmount uses the displayed limit when spent is zero and converted remaining exceeds it") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))

    currencyConverter.conversionRate = 3.0
    val enabled = mobilePayEnabled.copy(
      activeSpendingLimit = SpendingLimitMock(usd(dollars = 6.0)),
      balance = MobilePayBalance(
        spent = BitcoinMoney.zero(),
        available = BitcoinMoney.btc(3.0), // converts to $9, above the $6 limit
        limit = SpendingLimitMock(usd(dollars = 6.0))
      )
    )
    mobilePayStatusProvider.status.value = enabled

    mobilePayService.mobilePayData.test {
      awaitUntil(
        MobilePayEnabledData(
          activeSpendingLimit = enabled.activeSpendingLimit,
          remainingBitcoinSpendingAmount = enabled.balance!!.available,
          remainingFiatSpendingAmount = usd(dollars = 6.0),
          spentBitcoinAmount = BitcoinMoney.zero(),
          spentFiatAmount = usd(dollars = 0.0)
        )
      )
    }
  }

  test("remainingFiatSpendingAmount uses the displayed limit when spent is zero and converted remaining is below it") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))

    currencyConverter.conversionRate = 3.0
    val enabled = mobilePayEnabled.copy(
      activeSpendingLimit = SpendingLimitMock(usd(dollars = 6.0)),
      balance = MobilePayBalance(
        spent = BitcoinMoney.zero(),
        available = BitcoinMoney.btc(1.0), // converts to $3, below the $6 limit
        limit = SpendingLimitMock(usd(dollars = 6.0))
      )
    )
    mobilePayStatusProvider.status.value = enabled

    mobilePayService.mobilePayData.test {
      awaitUntil(
        MobilePayEnabledData(
          activeSpendingLimit = enabled.activeSpendingLimit,
          remainingBitcoinSpendingAmount = enabled.balance!!.available,
          remainingFiatSpendingAmount = usd(dollars = 6.0),
          spentBitcoinAmount = BitcoinMoney.zero(),
          spentFiatAmount = usd(dollars = 0.0)
        )
      )
    }
  }

  test("remainingFiatSpendingAmount is not clamped when spent is nonzero and converted remaining exceeds the limit") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))

    currencyConverter.conversionRate = 3.0
    val enabled = mobilePayEnabled.copy(
      activeSpendingLimit = SpendingLimitMock(usd(dollars = 6.0)),
      balance = MobilePayBalance(
        spent = BitcoinMoney.btc(0.1),
        available = BitcoinMoney.btc(3.0), // converts to $9, above the $6 limit
        limit = SpendingLimitMock(usd(dollars = 6.0))
      )
    )
    mobilePayStatusProvider.status.value = enabled

    mobilePayService.mobilePayData.test {
      awaitUntil(
        MobilePayEnabledData(
          activeSpendingLimit = enabled.activeSpendingLimit,
          remainingBitcoinSpendingAmount = enabled.balance!!.available,
          remainingFiatSpendingAmount = usd(dollars = 9.0),
          spentBitcoinAmount = enabled.balance.spent,
          spentFiatAmount = usd(dollars = 0.3)
        )
      )
    }
  }

  test("spentFiatAmount is clamped at the displayed limit when converted spent exceeds it") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))

    currencyConverter.conversionRate = 3.0
    val enabled = mobilePayEnabled.copy(
      activeSpendingLimit = SpendingLimitMock(usd(dollars = 6.0)),
      balance = MobilePayBalance(
        spent = BitcoinMoney.btc(3.0), // converts to $9, above the $6 limit
        available = BitcoinMoney.zero(),
        limit = SpendingLimitMock(usd(dollars = 6.0))
      )
    )
    mobilePayStatusProvider.status.value = enabled

    mobilePayService.mobilePayData.test {
      awaitUntil(
        MobilePayEnabledData(
          activeSpendingLimit = enabled.activeSpendingLimit,
          remainingBitcoinSpendingAmount = enabled.balance!!.available,
          remainingFiatSpendingAmount = usd(dollars = 0.0),
          spentBitcoinAmount = enabled.balance.spent,
          spentFiatAmount = usd(dollars = 6.0) // clamped from $9 down to the $6 limit
        )
      )
    }
  }

  test("spentFiatAmount is not clamped at equality with the limit") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))

    currencyConverter.conversionRate = 3.0
    val enabled = mobilePayEnabled.copy(
      activeSpendingLimit = SpendingLimitMock(usd(dollars = 6.0)),
      balance = MobilePayBalance(
        spent = BitcoinMoney.btc(2.0), // converts to exactly $6
        available = BitcoinMoney.zero(),
        limit = SpendingLimitMock(usd(dollars = 6.0))
      )
    )
    mobilePayStatusProvider.status.value = enabled

    mobilePayService.mobilePayData.test {
      awaitUntil(
        MobilePayEnabledData(
          activeSpendingLimit = enabled.activeSpendingLimit,
          remainingBitcoinSpendingAmount = enabled.balance!!.available,
          remainingFiatSpendingAmount = usd(dollars = 0.0),
          spentBitcoinAmount = enabled.balance.spent,
          spentFiatAmount = usd(dollars = 6.0)
        )
      )
    }
  }

  test("successfully signing a psbt with mobile pay") {
    accountService.setActiveAccount(FullAccountMock)
    mobilePayService.signPsbtWithMobilePay(PsbtMock, null)
      .value
      .isServerSigned()
      .shouldBeTrue()

    mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem().shouldBeTypeOf<Pair<Psbt, *>>().first.shouldBe(PsbtMock)
  }

  test("signing a psbt with mobile pay reserves its change before F8e publishes it") {
    bitcoinWalletService.spendingWallet.value = spendingWallet
    var reservedWhenSigned: List<Psbt>? = null
    mobilePaySigningF8eClient.onSignWithSpecificKeyset = {
      reservedWhenSigned = spendingWallet.reservedChange.toList()
    }

    mobilePayService.signPsbtWithMobilePay(PsbtMock, null).shouldBeOk()

    mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem()
    reservedWhenSigned.shouldBe(listOf(PsbtMock))
    // F8e's signatures aren't verified, so its response isn't recorded in the wallet.
    spendingWallet.recordedBroadcasts.shouldBeEmpty()
  }

  test("failing to sign a psbt with mobile pay keeps its change reserved but records nothing in the wallet") {
    bitcoinWalletService.spendingWallet.value = spendingWallet
    mobilePaySigningF8eClient.signWithSpecificKeysetResult =
      Err(HttpError.NetworkError(Error("no sign")))

    mobilePayService.signPsbtWithMobilePay(PsbtMock, null).isErr.shouldBeTrue()

    mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem()
    // F8e may have published the transaction even though the request failed.
    spendingWallet.reservedChange.shouldContainExactly(PsbtMock)
    spendingWallet.recordedBroadcasts.shouldBeEmpty()
  }

  test("failing to tweak a private psbt on the legacy path reserves no change") {
    bitcoinWalletService.spendingWallet.value = spendingWallet
    signingFlag.setFlagValue(BooleanFlag(false))
    chaincodeDelegationTweakService.psbtWithTweaksResult =
      Err(ChaincodeDelegationError.TweakComputation(null, "no tweak"))
    accountService.setActiveAccount(PrivateAccountMock)

    mobilePayService.signPsbtWithMobilePay(PsbtMock, null).isErr.shouldBeTrue()

    spendingWallet.reservedChange.shouldBeEmpty()
  }

  test("private psbt is tweaked on legacy path when commitment signing is off") {
    signingFlag.setFlagValue(BooleanFlag(false))
    val tweakedPsbt = PsbtMock.copy(base64 = "tweaked-${PsbtMock.base64}")
    chaincodeDelegationTweakService.psbtWithTweaksResult = Ok(tweakedPsbt)
    accountService.setActiveAccount(PrivateAccountMock)

    mobilePayService.signPsbtWithMobilePay(PsbtMock, null).shouldBeOk()

    chaincodeDelegationTweakService.psbtWithTweaksCalls.shouldBe(listOf(PsbtMock))
    val call = mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem().shouldBeTypeOf<Pair<Psbt, *>>()
    call.first.shouldBe(tweakedPsbt)
    call.second.shouldBeNull()
  }

  test("error signing a psbt with mobile pay") {
    accountService.setActiveAccount(FullAccountMock)
    mobilePaySigningF8eClient.signWithSpecificKeysetResult =
      Err(HttpError.NetworkError(Error("no sign")))
    mobilePayService.signPsbtWithMobilePay(PsbtMock, null)
      .isErr
      .shouldBeTrue()

    mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem().shouldBeTypeOf<Pair<Psbt, *>>().first.shouldBe(PsbtMock)
  }

  test("successfully signing a psbt with mobile pay with grant") {
    accountService.setActiveAccount(FullAccountMock)
    mobilePayService.signPsbtWithMobilePay(PsbtMock, FakeTxVerificationApproval)
      .value
      .isServerSigned()
      .shouldBeTrue()

    mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem().shouldBe(PsbtMock to FakeTxVerificationApproval)
  }

  test("verification required while signing a psbt with mobile pay") {
    accountService.setActiveAccount(FullAccountMock)
    mobilePaySigningF8eClient.signWithSpecificKeysetResult =
      Err(VerificationRequiredError)
    mobilePayService.signPsbtWithMobilePay(PsbtMock, null)
      .getError()
      .shouldNotBeNull()
      .shouldBeInstanceOf<VerificationRequiredError>()

    mobilePaySigningF8eClient.signWithSpecificKeysetCalls.awaitItem().shouldBeTypeOf<Pair<Psbt, *>>().first.shouldBe(PsbtMock)
  }

  test(
    "Given previous transactions and new transaction are below limit, mobile pay is available"
  ) {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
    mobilePayStatusProvider.status.value = mobilePayEnabled

    mobilePayService.mobilePayData.test {
      awaitUntil(mobilePayDataEnabled)
    }

    mobilePayService.getDailySpendingLimitStatus(
      transactionAmount = BitcoinMoney.sats(1000)
    ).shouldBe(
      DailySpendingLimitStatus.MobilePayAvailable
    )
  }

  test("Given that transaction amount is above the limit, hardware is required") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
    mobilePayStatusProvider.status.value = mobilePayEnabled

    mobilePayService.mobilePayData.test {
      awaitUntil(mobilePayDataEnabled)
    }

    mobilePayService.getDailySpendingLimitStatus(
      transactionAmount = BitcoinMoney.btc(2.0)
    ).shouldBe(
      DailySpendingLimitStatus.RequiresHardware
    )
  }

  test("Given that balance is null, hardware is required") {
    createBackgroundScope().launch {
      mobilePayService.executeWork()
    }
    accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
    mobilePayStatusProvider.status.value = MobilePayEnabled(
      activeSpendingLimit = SpendingLimitMock,
      balance = null
    )

    mobilePayService.getDailySpendingLimitStatus(
      transactionAmount = BitcoinMoney.btc(2.0)
    ).shouldBe(
      DailySpendingLimitStatus.RequiresHardware
    )
  }

  context("Send Max with frozen coins") {
    // 100k sats in total, 90k of them frozen, with 20k sats of Mobile Pay allowance left.
    val frozenCoin = BdkOutPoint(txid = "aa".repeat(32), vout = 0u)
    val unfrozenCoin = BdkOutPoint(txid = "bb".repeat(32), vout = 1u)
    val templateUtxo = TransactionsDataMock.utxos.confirmed.single()
    fun utxo(
      outPoint: BdkOutPoint,
      sats: ULong,
    ) = templateUtxo.copy(outPoint = outPoint, txOut = templateUtxo.txOut.copy(value = sats))
    val transactionsData = TransactionsDataMock.copy(
      balance = BitcoinBalanceFake(confirmed = BitcoinMoney.sats(100_000)),
      utxos = Utxos(
        confirmed = setOf(utxo(frozenCoin, 90_000u), utxo(unfrozenCoin, 10_000u)),
        unconfirmed = emptySet()
      )
    )

    suspend fun startWithAllowanceLeft() {
      // Keep the periodic status refresh, which starts once transactions load, out of these tests.
      appSessionManager.appDidEnterBackground()
      createBackgroundScope().launch {
        mobilePayService.executeWork()
      }
      bitcoinWalletService.transactionsData.value = transactionsData
      accountService.accountState.value = Ok(ActiveAccount(FullAccountMock))
      mobilePayStatusProvider.status.value = mobilePayEnabled.copy(
        balance = mobilePayBalance.copy(available = BitcoinMoney.sats(20_000))
      )
      mobilePayService.mobilePayData.test {
        awaitUntil { it is MobilePayEnabledData }
      }
    }

    fun sendMaxStatus() = mobilePayService.getDailySpendingLimitStatus(BitcoinTransactionSendAmount.SendAll)

    test("is checked at the unfrozen balance, which is what moves") {
      frozenOutPointsReader.freeze(frozenCoin)
      startWithAllowanceLeft()

      sendMaxStatus().shouldBe(DailySpendingLimitStatus.MobilePayAvailable)
    }

    test("is checked at the whole balance once the coin is unfrozen") {
      frozenOutPointsReader.freeze(frozenCoin)
      startWithAllowanceLeft()
      sendMaxStatus().shouldBe(DailySpendingLimitStatus.MobilePayAvailable)

      frozenOutPointsReader.freeze()

      sendMaxStatus().shouldBe(DailySpendingLimitStatus.RequiresHardware)
    }

    test("is checked at the whole balance when nothing is frozen") {
      startWithAllowanceLeft()

      sendMaxStatus().shouldBe(DailySpendingLimitStatus.RequiresHardware)
    }

    test("is checked at the whole balance on legacy BDK, which spends frozen coins") {
      bdk2Flag.setFlagValue(BooleanFlag(false))
      bdk2Flag.initializeFromDao()
      frozenOutPointsReader.freeze(frozenCoin)
      startWithAllowanceLeft()

      sendMaxStatus().shouldBe(DailySpendingLimitStatus.RequiresHardware)
    }

    test("is checked at the whole balance once freezes can't be read") {
      frozenOutPointsReader.freeze(frozenCoin)
      startWithAllowanceLeft()
      sendMaxStatus().shouldBe(DailySpendingLimitStatus.MobilePayAvailable)

      frozenOutPointsReader.result = Err(Error("db"))

      sendMaxStatus().shouldBe(DailySpendingLimitStatus.RequiresHardware)
    }

    test("is checked at the unfrozen balance again once a reader that threw recovers") {
      frozenOutPointsReader.throwOnNextCollect = RuntimeException("db")
      frozenOutPointsReader.freeze(frozenCoin)
      startWithAllowanceLeft()
      sendMaxStatus().shouldBe(DailySpendingLimitStatus.RequiresHardware)

      // Mobile Pay collects again after its first retry delay of a second.
      eventually(5.seconds) {
        sendMaxStatus().shouldBe(DailySpendingLimitStatus.MobilePayAvailable)
      }
    }
  }
})
