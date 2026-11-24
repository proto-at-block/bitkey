package build.wallet.debug

import app.cash.turbine.test
import bitkey.auth.AuthTokenScope.Global
import bitkey.metrics.MetricTrackerServiceFake
import bitkey.securitycenter.DelayNotifyConfigurationDaoFake
import bitkey.securitycenter.SecurityActionRecommendation
import bitkey.securitycenter.SecurityRecommendationInteractionDaoMock
import build.wallet.account.AccountServiceFake
import build.wallet.account.AccountStatus.NoAccount
import build.wallet.auth.AccountAuthTokensMock
import build.wallet.auth.AuthKeyRotationAttemptDaoMock
import build.wallet.auth.AuthTokensServiceFake
import build.wallet.availability.AuthSignatureStatus
import build.wallet.availability.F8eAuthSignatureStatusProviderFake
import build.wallet.bitcoin.AppPrivateKeyDaoFake
import build.wallet.bitcoin.BitcoinNetworkType.SIGNET
import build.wallet.bitcoin.metadata.CoinControlPreferenceFake
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.OutgoingTransactionDetailDaoMock
import build.wallet.bitcoin.transactions.TransactionPriorityPreferenceFake
import build.wallet.bitkey.auth.AppGlobalAuthKeyHwSignatureMock
import build.wallet.bitkey.auth.AppGlobalAuthKeypairMock
import build.wallet.bitkey.auth.AppGlobalAuthPublicKeyMock
import build.wallet.bitkey.auth.AppRecoveryAuthPublicKeyMock
import build.wallet.bitkey.f8e.FullAccountIdMock
import build.wallet.bitkey.hardware.HwAuthPublicKey
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.spending.AppSpendingKeypair
import build.wallet.bitkey.spending.AppSpendingPublicKeyMock
import build.wallet.chaincode.delegation.ChangeCommitmentServiceFake
import build.wallet.cloud.backup.csek.CsekDaoFake
import build.wallet.cloud.backup.local.CloudBackupDaoFake
import build.wallet.coachmark.CoachmarkIdentifier
import build.wallet.coachmark.CoachmarkServiceMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.encrypt.Secp256k1PublicKey
import build.wallet.firmware.FirmwareDeviceInfoDaoMock
import build.wallet.firmware.FirmwareMetadataDaoMock
import build.wallet.firmware.HardwareUnlockInfoServiceFake
import build.wallet.firmware.UnlockMethod
import build.wallet.fwup.FwupDataDaoMock
import build.wallet.home.GettingStartedTaskDaoMock
import build.wallet.inappsecurity.BiometricPreferenceFake
import build.wallet.inappsecurity.HideBalancePreferenceFake
import build.wallet.inheritance.InheritanceClaimsDaoFake
import build.wallet.keybox.KeyboxDaoMock
import build.wallet.keybox.keys.OnboardingAppKeyKeystoreFake
import build.wallet.limit.MobilePayServiceMock
import build.wallet.money.display.BitcoinDisplayPreferenceRepositoryMock
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryMock
import build.wallet.notifications.NotificationTouchpointDaoMock
import build.wallet.onboarding.OnboardingKeyboxHardwareKeys
import build.wallet.onboarding.OnboardingKeyboxHardwareKeysDaoFake
import build.wallet.onboarding.OnboardingKeyboxSealedCsekDaoMock
import build.wallet.onboarding.OnboardingKeyboxSealedSsekDaoFake
import build.wallet.onboarding.OnboardingKeyboxStepStateDaoMock
import build.wallet.platform.config.AppVariant
import build.wallet.pricechart.HomeActionVisibilityPreferenceFake
import build.wallet.recovery.DescriptorBackupVerificationDaoFake
import build.wallet.recovery.RecoveryDaoMock
import build.wallet.recovery.socrec.SocRecStartedChallengeDaoFake
import build.wallet.relationships.RelationshipsKeysDaoFake
import build.wallet.relationships.RelationshipsServiceMock
import build.wallet.testing.shouldBeOk
import build.wallet.time.ClockFake
import build.wallet.wallet.migration.MigrationServiceFake
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.datetime.Instant

class AppDataDeleterImplTests : FunSpec({

  val clock = ClockFake()
  val gettingStartedTaskDao = GettingStartedTaskDaoMock(turbines::create)
  val onboardingKeyboxSealedCsekDao = OnboardingKeyboxSealedCsekDaoMock()
  val onboardingKeyboxSealedSsekDao = OnboardingKeyboxSealedSsekDaoFake()
  val onboardingKeyboxStepStateDao =
    OnboardingKeyboxStepStateDaoMock(turbines::create)
  val notificationTouchpointDao = NotificationTouchpointDaoMock(turbines::create)

  val accountService = AccountServiceFake()
  val changeCommitmentService = ChangeCommitmentServiceFake()
  val authTokensService = AuthTokensServiceFake()
  val keyboxDao = KeyboxDaoMock(turbines::create)
  val mobilePayService = MobilePayServiceMock(turbines::create)
  val transactionDetailDao = OutgoingTransactionDetailDaoMock(turbines::create)
  val firmwareDeviceIdentifiersDao =
    FirmwareDeviceInfoDaoMock(turbines::create)
  val firmwareMetadataDao = FirmwareMetadataDaoMock(turbines::create)
  val transactionPriorityPreference = TransactionPriorityPreferenceFake()
  val coinControlPreference = CoinControlPreferenceFake()
  val onboardingAppKeyKeystoreFake = OnboardingAppKeyKeystoreFake()
  val onboardingKeyboxHwAuthPublicKeyDao = OnboardingKeyboxHardwareKeysDaoFake()
  val fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryMock(turbines::create)
  val bitcoinDisplayPreferenceRepository = BitcoinDisplayPreferenceRepositoryMock(turbines::create)
  val appPrivateKeyDao = AppPrivateKeyDaoFake()
  val cloudBackupDao = CloudBackupDaoFake()
  val relationshipsKeysDao = RelationshipsKeysDaoFake()
  val socRecStartedChallengeDao = SocRecStartedChallengeDaoFake()
  val relationshipsService = RelationshipsServiceMock(turbines::create, clock)
  val authKeyRotationAttemptMock = AuthKeyRotationAttemptDaoMock(turbines::create)
  val recoveryDaoMock = RecoveryDaoMock(turbines::create)
  val authSignatureStatusProvider = F8eAuthSignatureStatusProviderFake()
  val hardwareUnlockInfoService = HardwareUnlockInfoServiceFake()
  val fwupDataDao = FwupDataDaoMock(turbines::create)
  val securityRecommendationInteractionDao = SecurityRecommendationInteractionDaoMock()
  val delayNotifyConfigurationDao = DelayNotifyConfigurationDaoFake()
  val coachmarkService = CoachmarkServiceMock(
    turbineFactory = turbines::create
  )
  val descriptorBackupVerificationDao = DescriptorBackupVerificationDaoFake()
  val migrationService = MigrationServiceFake()
  val homeActionVisibilityPreference = HomeActionVisibilityPreferenceFake()

  fun appDataDeleter(appVariant: AppVariant) =
    AppDataDeleterImpl(
      appVariant = appVariant,
      accountService = accountService,
      changeCommitmentService = changeCommitmentService,
      authTokensService = authTokensService,
      gettingStartedTaskDao = gettingStartedTaskDao,
      keyboxDao = keyboxDao,
      notificationTouchpointDao = notificationTouchpointDao,
      onboardingKeyboxSealedCsekDao = onboardingKeyboxSealedCsekDao,
      onboardingKeyboxSealedSsekDao = onboardingKeyboxSealedSsekDao,
      onboardingKeyboxStepStateDao = onboardingKeyboxStepStateDao,
      onboardingKeyboxHardwareKeysDao = onboardingKeyboxHwAuthPublicKeyDao,
      mobilePayService = mobilePayService,
      outgoingTransactionDetailDao = transactionDetailDao,
      fwupDataDao = fwupDataDao,
      firmwareDeviceInfoDao = firmwareDeviceIdentifiersDao,
      firmwareMetadataDao = firmwareMetadataDao,
      transactionPriorityPreference = transactionPriorityPreference,
      coinControlPreference = coinControlPreference,
      onboardingAppKeyKeystore = onboardingAppKeyKeystoreFake,
      fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
      bitcoinDisplayPreferenceRepository = bitcoinDisplayPreferenceRepository,
      appPrivateKeyDao = appPrivateKeyDao,
      cloudBackupDao = cloudBackupDao,
      relationshipsKeysDao = relationshipsKeysDao,
      relationshipsService = relationshipsService,
      socRecStartedChallengeDao = socRecStartedChallengeDao,
      csekDao = CsekDaoFake(),
      authKeyRotationAttemptDao = authKeyRotationAttemptMock,
      recoveryDao = recoveryDaoMock,
      authSignatureStatusProvider = authSignatureStatusProvider,
      hideBalancePreference = HideBalancePreferenceFake(),
      homeActionVisibilityPreference = homeActionVisibilityPreference,
      biometricPreference = BiometricPreferenceFake(),
      inheritanceClaimsDao = InheritanceClaimsDaoFake(),
      metricTrackerService = MetricTrackerServiceFake(),
      hardwareUnlockInfoService = hardwareUnlockInfoService,
      securityRecommendationInteractionDao = securityRecommendationInteractionDao,
      delayNotifyConfigurationDao = delayNotifyConfigurationDao,
      coachmarkService = coachmarkService,
      descriptorBackupVerificationDao = descriptorBackupVerificationDao,
      migrationService = migrationService
    )

  beforeTest {
    accountService.reset()
    changeCommitmentService.reset()
    authTokensService.reset()
    onboardingKeyboxSealedCsekDao.reset()
    gettingStartedTaskDao.reset()
    transactionPriorityPreference.reset()
    coinControlPreference.reset()
    appPrivateKeyDao.reset()
    cloudBackupDao.reset()
    securityRecommendationInteractionDao.clear()
    delayNotifyConfigurationDao.reset()
    homeActionVisibilityPreference.clear()
    coachmarkService.defaultCoachmarks = listOf(CoachmarkIdentifier.PrivateWalletHomeCoachmark)
  }

  test("not allowed to delete app data in Customer builds") {
    shouldThrow<IllegalStateException> {
      appDataDeleter(AppVariant.Customer).deleteAll()
    }
  }

  listOf(AppVariant.Development, AppVariant.Team).forEach { variant ->
    test("delete app data for $variant") {
      accountService.setActiveAccount(FullAccountMock)
      appPrivateKeyDao.storeAppKeyPair(AppGlobalAuthKeypairMock)
      appPrivateKeyDao.storeAppSpendingKeyPair(AppSpendingKeypair)
      onboardingAppKeyKeystoreFake
        .persistAppKeys(
          AppSpendingPublicKeyMock,
          AppGlobalAuthPublicKeyMock,
          AppRecoveryAuthPublicKeyMock,
          SIGNET
        )
      onboardingKeyboxHwAuthPublicKeyDao.set(
        OnboardingKeyboxHardwareKeys(
          hwAuthPublicKey = HwAuthPublicKey(Secp256k1PublicKey("fake-hw")),
          appGlobalAuthKeyHwSignature = AppGlobalAuthKeyHwSignatureMock
        )
      )
      transactionPriorityPreference.set(FASTEST)
      coinControlPreference.set(true)
      socRecStartedChallengeDao.set("fake")
      authSignatureStatusProvider.updateAuthSignatureStatus(AuthSignatureStatus.Unauthenticated)
      authTokensService.setTokens(FullAccountIdMock, AccountAuthTokensMock, Global)
      securityRecommendationInteractionDao.recordRecommendationActive(
        id = SecurityActionRecommendation.BACKUP_MOBILE_KEY,
        triggeredAt = Instant.DISTANT_PAST,
        currentTime = Instant.DISTANT_FUTURE
      )
      delayNotifyConfigurationDao.setDelayNotifyPeriod(
        accountId = FullAccountMock.accountId,
        delayPeriodDays = 14
      )
      homeActionVisibilityPreference.setBuyVisible(false)
      homeActionVisibilityPreference.setSellVisible(false)

      appDataDeleter(variant).deleteAll()

      changeCommitmentService.cacheClearCount shouldBe 1
      accountService.accountState.value.shouldBeOk(NoAccount)
      appPrivateKeyDao.asymmetricKeys.shouldBeEmpty()
      authTokensService.getTokens(FullAccountIdMock, Global).shouldBeOk(null)
      gettingStartedTaskDao.clearTasksCalls.awaitItem()
      keyboxDao.clearCalls.awaitItem()
      mobilePayService.deleteLocalCalls.awaitItem()
      transactionDetailDao.clearCalls.awaitItem()
      notificationTouchpointDao.clearCalls.awaitItem()
      onboardingKeyboxStepStateDao.clearCalls.awaitItem()
      onboardingKeyboxSealedCsekDao.sealedCsek.shouldBeNull()
      fwupDataDao.clearCalls.awaitItem()
      firmwareDeviceIdentifiersDao.clearCalls.awaitItem()
      firmwareMetadataDao.clearCalls.awaitItem()
      transactionPriorityPreference.preference.shouldBeNull()
      homeActionVisibilityPreference.isBuyVisible.value.shouldBe(true)
      homeActionVisibilityPreference.isSellVisible.value.shouldBe(true)
      coinControlPreference.enabled.value.shouldBe(false)
      onboardingAppKeyKeystoreFake.appKeys.shouldBeNull()
      fiatCurrencyPreferenceRepository.clearCalls.awaitItem()
      bitcoinDisplayPreferenceRepository.clearCalls?.awaitItem()
      authKeyRotationAttemptMock.clearCalls.awaitItem()
      onboardingKeyboxHwAuthPublicKeyDao.keys?.hwAuthPublicKey.shouldBeNull()
      socRecStartedChallengeDao.pendingChallengeId.shouldBeNull()
      recoveryDaoMock.clearCalls.awaitItem()
      authSignatureStatusProvider.authSignatureStatus().value.shouldBe(AuthSignatureStatus.Authenticated)
      hardwareUnlockInfoService.countUnlockInfo(UnlockMethod.BIOMETRICS).test { awaitItem() shouldBe 0 }
      coachmarkService.defaultCoachmarks.shouldBeEmpty()

      cloudBackupDao.shouldBeEmpty()
      securityRecommendationInteractionDao.getAllInteractions().first().shouldBeEmpty()
      delayNotifyConfigurationDao.getDelayNotifyPeriod(FullAccountMock.accountId)
        .first()
        .shouldBeNull()
    }
  }
})
