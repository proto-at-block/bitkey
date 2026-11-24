@file:OptIn(ExperimentalCoroutinesApi::class)

package build.wallet.limit

import bitkey.verification.TxVerificationApproval
import build.wallet.account.AccountService
import build.wallet.account.AccountStatus
import build.wallet.account.getAccount
import build.wallet.analytics.events.EventTracker
import build.wallet.analytics.v1.Action.ACTION_APP_MOBILE_TRANSACTIONS_DISABLED
import build.wallet.analytics.v1.Action.ACTION_APP_MOBILE_TRANSACTIONS_ENABLED
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.balance.unfrozenBalance
import build.wallet.bitcoin.metadata.FrozenOutPointsReader
import build.wallet.bitcoin.transactions.BitcoinTransactionSendAmount
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.Psbt
import build.wallet.bitkey.account.FullAccount
import build.wallet.chaincode.delegation.ChaincodeDelegationTweakService
import build.wallet.changecommitment.ChangeCommitmentAuthorizer
import build.wallet.changecommitment.ChangeCommitmentEnrollmentError
import build.wallet.changecommitment.ChangeCommitmentEnrollmentService
import build.wallet.changecommitment.ChangeCommitmentSigningService
import build.wallet.coroutines.flow.tickerFlow
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.ensure
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClient
import build.wallet.f8e.mobilepay.MobilePaySpendingLimitF8eClient
import build.wallet.feature.flags.Bdk2FeatureFlag
import build.wallet.feature.flags.ChangeCommitmentEnrollmentFeatureFlag
import build.wallet.feature.flags.ChangeCommitmentSigningFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.ktor.result.HttpError
import build.wallet.limit.DailySpendingLimitStatus.MobilePayAvailable
import build.wallet.limit.DailySpendingLimitStatus.RequiresHardware
import build.wallet.limit.MobilePayData.*
import build.wallet.limit.MobilePayStatus.MobilePayDisabled
import build.wallet.limit.MobilePayStatus.MobilePayEnabled
import build.wallet.logging.LogLevel
import build.wallet.logging.logFailure
import build.wallet.logging.logWarn
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.money.currency.BTC
import build.wallet.money.currency.FiatCurrency
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.money.exchange.CurrencyConverter
import build.wallet.money.exchange.ExchangeRate
import build.wallet.money.exchange.ExchangeRateService
import build.wallet.platform.app.AppSessionManager
import build.wallet.platform.settings.Locale
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.coroutines.coroutineBinding
import com.github.michaelbull.result.get
import com.github.michaelbull.result.onFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

@BitkeyInject(AppScope::class)
class MobilePayServiceImpl(
  private val changeCommitmentEnrollmentService: ChangeCommitmentEnrollmentService,
  private val changeCommitmentSigningService: ChangeCommitmentSigningService,
  private val changeCommitmentSigningFeatureFlag: ChangeCommitmentSigningFeatureFlag,
  private val changeCommitmentEnrollmentFeatureFlag: ChangeCommitmentEnrollmentFeatureFlag,
  private val eventTracker: EventTracker,
  private val spendingLimitDao: SpendingLimitDao,
  private val spendingLimitF8eClient: MobilePaySpendingLimitF8eClient,
  private val mobilePayStatusRepository: MobilePayStatusRepository,
  private val appSessionManager: AppSessionManager,
  private val bitcoinWalletService: BitcoinWalletService,
  private val accountService: AccountService,
  private val currencyConverter: CurrencyConverter,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val mobilePaySigningF8eClient: MobilePaySigningF8eClient,
  private val mobilePaySyncFrequency: MobilePaySyncFrequency,
  private val exchangeRateService: ExchangeRateService,
  private val chaincodeDelegationTweakService: ChaincodeDelegationTweakService,
  private val frozenOutPointsReader: FrozenOutPointsReader,
  private val bdk2FeatureFlag: Bdk2FeatureFlag,
) : MobilePayService, MobilePayBalanceSyncWorker {

  override val mobilePayData = MutableStateFlow<MobilePayData?>(null)

  /**
   * The active account's frozen outpoints, kept current so that the Send Max check can read them
   * without suspending. Null until they've been read, and while they can't be.
   */
  private val frozenOutPoints = MutableStateFlow<Set<BdkOutPoint>?>(null)

  override suspend fun executeWork() {
    coroutineScope {
      launch {
        // Keep our in-memory cache of mobile pay data up to date by subscribing to
        // the mobile pay status repository.
        accountService.accountStatus()
          .flatMapLatest { accountStatusResult ->
            val accountStatus = accountStatusResult.get()
            if (accountStatus is AccountStatus.ActiveAccount && accountStatus.account is FullAccount) {
              combine(
                mobilePayStatusRepository.status(accountStatus.account as FullAccount),
                fiatCurrencyPreferenceRepository.fiatCurrencyPreference,
                exchangeRateService.exchangeRates
              ) { mobilePayStatus, fiatCurrency, exchangeRates ->
                mobilePayStatus.toMobilePayData(fiatCurrency, exchangeRates)
              }
            } else {
              // If we don't have an active full account, mobile pay data is just null
              flowOf(null)
            }
          }.collect(mobilePayData)
      }

      launch {
        frozenOutPointsReader.frozenOutPointsUpdates()
          // Keep a reader failure from cancelling the other Mobile Pay collectors in this scope,
          // and collect again so the cache recovers. The reader reports read failures as values,
          // so this only handles an unexpected exception.
          .retryWhen { error, attempt ->
            logWarn(throwable = error) { "Frozen outpoints for Mobile Pay stopped updating" }
            frozenOutPoints.value = null
            // Doubles from 1s up to about 4 minutes.
            delay(1.seconds * (1 shl attempt.coerceAtMost(8).toInt()))
            true
          }
          .collect { result ->
            frozenOutPoints.value = result
              .logFailure(logLevel = LogLevel.Warn) { "Unable to read frozen outpoints for Mobile Pay" }
              .get()
          }
      }

      // periodically sync mobile pay status from f8e
      launch {
        bitcoinWalletService.transactionsData().collectLatest { transactions ->
          if (transactions != null) {
            tickerFlow(mobilePaySyncFrequency.value)
              .filter { appSessionManager.isAppForegrounded() }
              .collectLatest {
                mobilePayStatusRepository.refreshStatus()
              }
          }
        }
      }
    }
  }

  override suspend fun deleteLocal(): Result<Unit, Error> {
    return spendingLimitDao.removeAllLimits()
  }

  override suspend fun signPsbtWithMobilePay(
    psbt: Psbt,
    grant: TxVerificationApproval?,
    authorizeChangeCommitment: ChangeCommitmentAuthorizer?,
  ): Result<Psbt, Error> =
    coroutineBinding {
      val account = accountService.getAccount<FullAccount>().bind()
      val signingEnabled = changeCommitmentSigningFeatureFlag.isEnabled()
      val enrollmentEnabled = changeCommitmentEnrollmentFeatureFlag.isEnabled()
      val keyset = account.keybox.activeSpendingKeyset

      // ChangeCommitmentSigningService reserves change itself, just before each F8e request.
      if (signingEnabled && keyset.isPrivateWallet) {
        return@coroutineBinding if (
          enrollmentEnabled || keyset.f8eSpendingKeyset.changeCommitment != null
        ) {
          changeCommitmentSigningService.sign(
            account, psbt, grant,
            authorize = authorizeChangeCommitment.takeIf { enrollmentEnabled }
          ).bind()
        } else {
          // Bound proof recovery to one additional attempt, without prompting for hardware.
          changeCommitmentSigningService.signWithoutCommitment(account, psbt, grant).bind()
        }
      }
      val psbtToSign = if (account.keybox.activeSpendingKeyset.isPrivateWallet) {
        chaincodeDelegationTweakService
          .psbtWithTweaks(psbt)
          .bind()
      } else {
        psbt
      }

      // F8e publishes the transaction when it signs it, so reserve its change first: if the app
      // never learns the outcome, the next send must not reuse that change address. Reserving
      // here rather than earlier means a failure before the request costs no change index.
      // Tweaking only adds signing metadata, so [psbt] has the same outputs as the PSBT F8e
      // signs. The signed transaction isn't recorded in the wallet here, because its signatures
      // come from F8e unverified; the app's own broadcast records it once Electrum accepts it.
      bitcoinWalletService.spendingWallet().value
        ?.reserveChange(psbt = psbt)
        ?.logFailure(logLevel = LogLevel.Warn) { "Failed to reserve Mobile Pay change" }

      mobilePaySigningF8eClient.signWithSpecificKeyset(
        f8eEnvironment = account.config.f8eEnvironment,
        fullAccountId = account.accountId,
        keysetId = keyset.f8eSpendingKeyset.keysetId,
        psbt = psbtToSign,
        grant = grant
      ).bind()
    }

  override fun getDailySpendingLimitStatus(
    transactionAmount: BitcoinMoney,
  ): DailySpendingLimitStatus {
    // If F8e did not return a current balance, we fall back to requiring hardware
    return when (val data = mobilePayData.value) {
      null -> RequiresHardware
      else -> when (data) {
        is MobilePayDisabledData -> RequiresHardware
        is MobilePayEnabledData -> {
          val remainingBitcoinAmount = data.remainingBitcoinSpendingAmount
          if (remainingBitcoinAmount != null && transactionAmount <= remainingBitcoinAmount) {
            MobilePayAvailable
          } else {
            RequiresHardware
          }
        }
      }
    }
  }

  override fun getDailySpendingLimitStatus(
    transactionAmount: BitcoinTransactionSendAmount,
  ): DailySpendingLimitStatus {
    val amount = when (transactionAmount) {
      is BitcoinTransactionSendAmount.ExactAmount -> transactionAmount.money
      BitcoinTransactionSendAmount.SendAll -> {
        val data = bitcoinWalletService.transactionsData().value ?: return RequiresHardware
        // Send Max leaves frozen coins behind on BDK 2, so only the unfrozen balance moves. Legacy
        // BDK spends frozen coins too. Until freezes have been read, or if they can't be, check the
        // whole balance, which can only ask for hardware more often than needed. The unfrozen
        // balance can in theory ask for less: if a coin is unfrozen before the cache catches up,
        // or frozen after the PSBT is built, more moves than was checked. F8e enforces the limit
        // when it signs, so it rejects the Mobile Pay signature in that case.
        val frozen = frozenOutPoints.value.takeIf { bdk2FeatureFlag.isEnabled() }
        if (frozen == null) data.balance.total else data.unfrozenBalance(frozen).total
      }
    }

    return getDailySpendingLimitStatus(amount)
  }

  override suspend fun disable(): Result<Unit, Error> =
    coroutineBinding {
      val account = accountService.getAccount<FullAccount>().bind()
      // TODO (W-4166): Currently, if the F8e request fails, we do not handle the error at all.
      //  We should handle that so F8e/App should _never_ be out of sync
      spendingLimitF8eClient.disableMobilePay(account.config.f8eEnvironment, account.accountId)

      spendingLimitDao.disableSpendingLimit()
        .bind()

      eventTracker.track(ACTION_APP_MOBILE_TRANSACTIONS_DISABLED)
    }

  override suspend fun setLimit(
    spendingLimit: SpendingLimit,
    proof: PrivilegedActionProof,
    locale: Locale,
  ): Result<Unit, Error> {
    return coroutineBinding {
      val account = accountService.getAccount<FullAccount>().bind()
      ensure(!changeCommitmentEnrollmentService.requiresEnrollment(account.keybox).first().bind()) {
        ChangeCommitmentEnrollmentError.EnrollmentRequired
      }
      spendingLimitF8eClient
        .setSpendingLimit(
          fullAccountId = account.accountId,
          f8eEnvironment = account.config.f8eEnvironment,
          limit = spendingLimit,
          proof = proof,
          locale = locale
        )
        .onFailure { error ->
          Err(error).logFailure(
            logLevel = when (error) {
              is HttpError.NetworkError -> LogLevel.Info
              else -> LogLevel.Error
            }
          ) { "Unable to save limit to the backend" }
        }
        .bind()

      // save new active limit to local database
      spendingLimitDao
        .saveAndSetSpendingLimit(limit = spendingLimit)
        .logFailure { "Failed to update local limit database" }
        .bind()

      eventTracker.track(ACTION_APP_MOBILE_TRANSACTIONS_ENABLED)
    }
  }

  private fun MobilePayStatus.toMobilePayData(
    fiatCurrency: FiatCurrency,
    exchangeRates: List<ExchangeRate>,
  ) = when (this) {
    is MobilePayDisabled -> MobilePayDisabledData(mostRecentSpendingLimit)
    is MobilePayEnabled -> {
      val convertedLimit = convertSpendingLimitToCurrency(
        activeSpendingLimit,
        fiatCurrency,
        exchangeRates
      )
      MobilePayEnabledData(
        activeSpendingLimit = convertedLimit,
        remainingBitcoinSpendingAmount = balance?.available,
        remainingFiatSpendingAmount = balance?.let {
          remainingFiat(it, convertedLimit, fiatCurrency, exchangeRates)
        },
        spentBitcoinAmount = balance?.spent,
        spentFiatAmount = balance?.spent?.let {
          clampedSpentFiat(it, convertedLimit, fiatCurrency, exchangeRates)
        }
      )
    }
  }

  /**
   * Converts the server-provided spending limit into the user's local currency, if they differ.
   *
   * F8e persists the user's original currency preference when setting a mobile pay spending limit.
   * However, the user can later change their currency preference (e.g. when traveling), and we want
   * mobile pay to continue working. Yet, we don't want to require the user to have to update their
   * mobile pay settings as currency is an *appearance*, so we convert to the current currency preference.
   * locally.
   *
   * Returns null if currency conversion fails.
   */
  private fun convertSpendingLimitToCurrency(
    spendingLimit: SpendingLimit,
    fiatCurrency: FiatCurrency,
    exchangeRates: List<ExchangeRate>,
  ): SpendingLimit? {
    if (spendingLimit.amount.currency == fiatCurrency) return spendingLimit

    // First, convert the spending limit fiat into BTC.
    val btcAmount = currencyConverter.convert(spendingLimit.amount, BTC, exchangeRates)

    // Then, convert it into the user's currency preference.
    return btcAmount?.let {
      currencyConverter.convert(btcAmount, fiatCurrency, exchangeRates) as FiatMoney
    }?.let { spendingLimit.copy(amount = it) }
  }

  /**
   * When nothing has been spent, returns the displayed limit so 0 sats remaining doesn't render as
   * a converted-from-sats value that disagrees with the limit by a minor unit.
   */
  private fun remainingFiat(
    balance: MobilePayBalance,
    convertedLimit: SpendingLimit?,
    fiatCurrency: FiatCurrency,
    exchangeRates: List<ExchangeRate>,
  ): FiatMoney? =
    if (balance.spent.isZero) {
      convertedLimit?.amount
    } else {
      currencyConverter.convert(balance.available, fiatCurrency, exchangeRates) as FiatMoney?
    }

  /**
   * Clamps the fiat-converted spent amount at [convertedLimit] so the displayed "spent" never
   * exceeds the displayed limit when rate-drift would otherwise push it over.
   */
  private fun clampedSpentFiat(
    spent: BitcoinMoney,
    convertedLimit: SpendingLimit?,
    fiatCurrency: FiatCurrency,
    exchangeRates: List<ExchangeRate>,
  ): FiatMoney? {
    val spentFiat = currencyConverter.convert(spent, fiatCurrency, exchangeRates) as FiatMoney?
      ?: return null
    val limitAmount = convertedLimit?.amount ?: return spentFiat
    return if (spentFiat > limitAmount) limitAmount else spentFiat
  }
}
