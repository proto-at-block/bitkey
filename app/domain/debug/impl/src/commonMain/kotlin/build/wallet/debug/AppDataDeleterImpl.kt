package build.wallet.debug

import bitkey.firmware.HardwareUnlockInfoService
import bitkey.metrics.MetricTrackerService
import bitkey.recovery.DescriptorBackupVerificationDao
import bitkey.securitycenter.DelayNotifyConfigurationDao
import bitkey.securitycenter.SecurityRecommendationInteractionDao
import build.wallet.account.AccountService
import build.wallet.auth.AuthKeyRotationAttemptDao
import build.wallet.auth.AuthTokensService
import build.wallet.availability.F8eAuthSignatureStatusProvider
import build.wallet.bitcoin.AppPrivateKeyDao
import build.wallet.bitcoin.metadata.CoinControlPreference
import build.wallet.bitcoin.transactions.OutgoingTransactionDetailDao
import build.wallet.bitcoin.transactions.TransactionPriorityPreference
import build.wallet.chaincode.delegation.ChangeCommitmentService
import build.wallet.cloud.backup.csek.CsekDao
import build.wallet.cloud.backup.local.CloudBackupDao
import build.wallet.coachmark.CoachmarkService
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.firmware.FirmwareDeviceInfoDao
import build.wallet.firmware.FirmwareMetadataDao
import build.wallet.fwup.FwupDataDao
import build.wallet.home.GettingStartedTaskDao
import build.wallet.inappsecurity.BiometricPreference
import build.wallet.inappsecurity.HideBalancePreference
import build.wallet.inheritance.InheritanceClaimsDao
import build.wallet.keybox.KeyboxDao
import build.wallet.keybox.keys.OnboardingAppKeyKeystore
import build.wallet.limit.MobilePayService
import build.wallet.logging.logDebug
import build.wallet.money.display.BitcoinDisplayPreferenceRepository
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.notifications.NotificationTouchpointDao
import build.wallet.pricechart.HomeActionVisibilityPreference
import build.wallet.onboarding.OnboardingKeyboxHardwareKeysDao
import build.wallet.onboarding.OnboardingKeyboxSealedCsekDao
import build.wallet.onboarding.OnboardingKeyboxSealedSsekDao
import build.wallet.onboarding.OnboardingKeyboxStepStateDao
import build.wallet.platform.config.AppVariant
import build.wallet.platform.config.AppVariant.Customer
import build.wallet.recovery.RecoveryDao
import build.wallet.recovery.socrec.SocRecStartedChallengeDao
import build.wallet.relationships.RelationshipsKeysDao
import build.wallet.relationships.RelationshipsService
import build.wallet.wallet.migration.MigrationService
import build.wallet.wallet.migration.MigrationType
import com.github.michaelbull.result.coroutines.coroutineBinding

@BitkeyInject(AppScope::class)
class AppDataDeleterImpl(
  private val appVariant: AppVariant,
  private val appPrivateKeyDao: AppPrivateKeyDao,
  private val accountService: AccountService,
  private val changeCommitmentService: ChangeCommitmentService,
  private val authTokensService: AuthTokensService,
  private val gettingStartedTaskDao: GettingStartedTaskDao,
  private val keyboxDao: KeyboxDao,
  private val notificationTouchpointDao: NotificationTouchpointDao,
  private val onboardingKeyboxSealedCsekDao: OnboardingKeyboxSealedCsekDao,
  private val onboardingKeyboxSealedSsekDao: OnboardingKeyboxSealedSsekDao,
  private val onboardingKeyboxStepStateDao: OnboardingKeyboxStepStateDao,
  private val onboardingKeyboxHardwareKeysDao: OnboardingKeyboxHardwareKeysDao,
  private val mobilePayService: MobilePayService,
  private val outgoingTransactionDetailDao: OutgoingTransactionDetailDao,
  private val fwupDataDao: FwupDataDao,
  private val firmwareDeviceInfoDao: FirmwareDeviceInfoDao,
  private val firmwareMetadataDao: FirmwareMetadataDao,
  private val transactionPriorityPreference: TransactionPriorityPreference,
  private val coinControlPreference: CoinControlPreference,
  private val onboardingAppKeyKeystore: OnboardingAppKeyKeystore,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val bitcoinDisplayPreferenceRepository: BitcoinDisplayPreferenceRepository,
  private val cloudBackupDao: CloudBackupDao,
  private val relationshipsKeysDao: RelationshipsKeysDao,
  private val relationshipsService: RelationshipsService,
  private val socRecStartedChallengeDao: SocRecStartedChallengeDao,
  private val csekDao: CsekDao,
  private val authKeyRotationAttemptDao: AuthKeyRotationAttemptDao,
  private val recoveryDao: RecoveryDao,
  private val authSignatureStatusProvider: F8eAuthSignatureStatusProvider,
  private val hideBalancePreference: HideBalancePreference,
  private val homeActionVisibilityPreference: HomeActionVisibilityPreference,
  private val biometricPreference: BiometricPreference,
  private val inheritanceClaimsDao: InheritanceClaimsDao,
  private val metricTrackerService: MetricTrackerService,
  private val hardwareUnlockInfoService: HardwareUnlockInfoService,
  private val securityRecommendationInteractionDao: SecurityRecommendationInteractionDao,
  private val delayNotifyConfigurationDao: DelayNotifyConfigurationDao,
  private val coachmarkService: CoachmarkService,
  private val descriptorBackupVerificationDao: DescriptorBackupVerificationDao,
  private val migrationService: MigrationService,
) : AppDataDeleter {
  override suspend fun deleteAll() =
    coroutineBinding {
      check(appVariant != Customer) {
        "Not allowed to delete app data in Customer builds."
      }
      changeCommitmentService.clearChangeCommitmentCache()
      appPrivateKeyDao.clear()
      gettingStartedTaskDao.clearTasks()
      notificationTouchpointDao.clear()
      onboardingKeyboxSealedCsekDao.clear()
      onboardingKeyboxSealedSsekDao.clear()
      onboardingKeyboxStepStateDao.clear()
      onboardingKeyboxHardwareKeysDao.clear()
      mobilePayService.deleteLocal()
      outgoingTransactionDetailDao.clear()
      fwupDataDao.clear()
      firmwareDeviceInfoDao.clear()
      firmwareMetadataDao.clear()
      authTokensService.clear()
      transactionPriorityPreference.clear()
      coinControlPreference.clear()
      onboardingAppKeyKeystore.clear()
      fiatCurrencyPreferenceRepository.clear()
      bitcoinDisplayPreferenceRepository.clear()
      cloudBackupDao.clear()
      relationshipsKeysDao.clear()
      relationshipsService.clear()
      csekDao.clear()
      socRecStartedChallengeDao.clear()
      authKeyRotationAttemptDao.clear()
      recoveryDao.clear()
      authSignatureStatusProvider.clear()
      biometricPreference.clear()
      hideBalancePreference.clear()
      homeActionVisibilityPreference.clear()
      inheritanceClaimsDao.clear()
      metricTrackerService.clearMetrics()
      hardwareUnlockInfoService.clear()
      securityRecommendationInteractionDao.clear()
      delayNotifyConfigurationDao.clear()
      coachmarkService.resetCoachmarks()
      descriptorBackupVerificationDao.clear()
      migrationService.clearMigration(MigrationType.PrivateWalletMigration)
      migrationService.clearMigration(MigrationType.W3Upgrade)

      // Make sure we clear Account data last because this will transition the UI
      accountService.clear().bind()
      keyboxDao.clear().bind()

      logDebug { "Successfully unpaired active keybox" }
    }
}
