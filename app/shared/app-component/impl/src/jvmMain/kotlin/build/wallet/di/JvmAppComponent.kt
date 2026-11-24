package build.wallet.di

import bitkey.account.AccountConfigService
import bitkey.f8e.account.UpdateDescriptorBackupsF8eClient
import bitkey.f8e.account.WalletMetadataBackupF8eClient
import bitkey.f8e.privilegedactions.ConfigureDelayDurationF8eClient
import bitkey.metrics.MetricTrackerService
import bitkey.notifications.NotificationsPreferencesCachedProvider
import bitkey.onboarding.CreateLiteAccountService
import bitkey.privilegedactions.ActionProofService
import bitkey.privilegedactions.FingerprintResetService
import bitkey.recovery.DescriptorBackupService
import bitkey.recovery.RecoveryStatusService
import bitkey.recovery.WalletMetadataServerBackupService
import bitkey.recovery.fundslost.FundsLostRiskService
import bitkey.securitycenter.SecurityActionsService
import build.wallet.account.AccountService
import build.wallet.account.analytics.AppInstallationDao
import build.wallet.auth.AuthTokensService
import build.wallet.auth.FullAccountAuthKeyRotationService
import build.wallet.availability.AppFunctionalityService
import build.wallet.availability.F8eNetworkReachabilityService
import build.wallet.availability.NetworkReachabilityProvider
import build.wallet.bitcoin.AppPrivateKeyDao
import build.wallet.bitcoin.blockchain.BitcoinBlockchain
import build.wallet.bitcoin.export.ExportTransactionsService
import build.wallet.bitcoin.fees.BitcoinFeeRateEstimator
import build.wallet.bitcoin.fees.BitcoinTransactionFeeEstimator
import build.wallet.bitcoin.keys.ExtendedKeyGenerator
import build.wallet.bitcoin.sync.ElectrumServerSettingProvider
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.SpeedUpTransactionService
import build.wallet.bitcoin.utxo.UtxoConsolidationService
import build.wallet.bitcoin.wallet.SpendingWalletProvider
import build.wallet.cloud.backup.*
import build.wallet.cloud.backup.csek.CsekDao
import build.wallet.cloud.backup.csek.SekGenerator
import build.wallet.cloud.backup.local.CloudBackupDao
import build.wallet.cloud.backup.socrec.SocRecCloudBackupSyncWorker
import build.wallet.cloud.store.CloudFileStore
import build.wallet.cloud.store.CloudKeyValueStore
import build.wallet.cloud.store.CloudStoreAccountRepository
import build.wallet.cloud.store.WritableCloudStoreAccountRepository
import build.wallet.debug.AppDataDeleter
import build.wallet.debug.cloud.CloudBackupDeleter
import build.wallet.encrypt.MessageSigner
import build.wallet.encrypt.Secp256k1KeyGenerator
import build.wallet.f8e.auth.AuthF8eClient
import build.wallet.f8e.debug.NetworkingDebugService
import build.wallet.f8e.mobilepay.MobilePaySigningF8eClient
import build.wallet.f8e.notifications.NotificationTouchpointF8eClient
import build.wallet.f8e.onboarding.CreateAccountKeysetF8eClient
import build.wallet.f8e.onboarding.CreateAccountKeysetV2F8eClient
import build.wallet.f8e.recovery.HardwareAuthKeyAvailabilityF8eClient
import build.wallet.f8e.recovery.ListKeysetsF8eClient
import build.wallet.f8e.recovery.UpdateDelayNotifyPeriodForTestingApi
import build.wallet.feature.FeatureFlagService
import build.wallet.feature.flags.*
import build.wallet.firmware.FirmwareDeviceInfoDao
import build.wallet.fwup.FirmwareDataService
import build.wallet.home.GettingStartedTaskDao
import build.wallet.inheritance.InheritanceService
import build.wallet.inheritance.InheritanceUpsellService
import build.wallet.keybox.KeyboxDao
import build.wallet.keybox.keys.AppKeysGenerator
import build.wallet.keybox.keys.OnboardingAppKeyKeystore
import build.wallet.keybox.wallet.AppSpendingWalletProvider
import build.wallet.keybox.wallet.KeysetWalletProvider
import build.wallet.limit.MobilePayService
import build.wallet.logging.LoggerInitializer
import build.wallet.memfault.MemfaultClientMock
import build.wallet.nfc.BitkeyW1CommandsFake
import build.wallet.nfc.BitkeyW3CommandsFake
import build.wallet.nfc.FakeHardwareKeyStore
import build.wallet.nfc.transaction.PairingTransactionProvider
import build.wallet.onboarding.*
import build.wallet.partnerships.PartnershipPurchaseService
import build.wallet.partnerships.PartnershipTransactionsService
import build.wallet.platform.app.AppSessionManager
import build.wallet.platform.connectivity.InternetConnectionCheckerImpl
import build.wallet.platform.data.FileDirectoryProvider
import build.wallet.platform.device.DeviceInfoProvider
import build.wallet.platform.haptics.Haptics
import build.wallet.platform.permissions.PushNotificationPermissionStatusProvider
import build.wallet.platform.sharing.SharingManagerFake
import build.wallet.recovery.LostAppAndCloudRecoveryService
import build.wallet.recovery.RecoveryDao
import build.wallet.recovery.socrec.*
import build.wallet.relationships.*
import build.wallet.statemachine.data.recovery.sweep.SweepDataStateMachine
import build.wallet.store.EncryptedKeyValueStoreFactory
import build.wallet.wallet.migration.PrivateWalletMigrationDao
import build.wallet.wallet.migration.MigrationService
import build.wallet.worker.AppWorkerExecutor
import kotlinx.coroutines.CoroutineScope

/**
 * These dependencies are exposed to be accessed by JVM test code at runtime, for testing purposes.
 *
 * In order to access a different/new dependency from JVM test code, add it here - assuming the
 * dependency is provided using kotlin-inject annotations (``, etc).
 *
 * The actual component implementation is in [JvmAppComponentImpl].
 */
interface JvmAppComponent {
  val accountService: AccountService
  val actionProofService: ActionProofService
  val appInstallationDao: AppInstallationDao
  val jsonSerializer: JsonSerializer
  val accountConfigService: AccountConfigService
  val appCoroutineScope: CoroutineScope
  val appDataDeleter: AppDataDeleter
  val appKeysGenerator: AppKeysGenerator
  val appPrivateKeyDao: AppPrivateKeyDao
  val appSessionManager: AppSessionManager
  val deviceInfoProvider: DeviceInfoProvider
  val haptics: Haptics
  val appSpendingWalletProvider: AppSpendingWalletProvider
  val appWorkerExecutor: AppWorkerExecutor
  val authF8eClient: AuthF8eClient
  val authTokensService: AuthTokensService
  val bdk2InitialSyncCompletionDaoFake: Bdk2InitialSyncCompletionDaoFake
  val bitcoinBlockchain: BitcoinBlockchain
  val bitcoinWalletService: BitcoinWalletService
  val cloudBackupDao: CloudBackupDao
  val cloudBackupDeleter: CloudBackupDeleter
  val socRecCloudBackupSyncWorker: SocRecCloudBackupSyncWorker
  val cloudBackupService: CloudBackupService
  val cloudBackupStore: CloudBackupStore
  val cloudFileStore: CloudFileStore
  val cloudKeyValueStore: CloudKeyValueStore
  val cloudStoreAccountRepository: CloudStoreAccountRepository
  val configureDelayDurationF8eClient: ConfigureDelayDurationF8eClient
  val createAccountKeysetF8eClient: CreateAccountKeysetF8eClient
  val createAccountKeysetV2F8eClient: CreateAccountKeysetV2F8eClient
  val hardwareAuthKeyAvailabilityF8eClient: HardwareAuthKeyAvailabilityF8eClient
  val listKeysetsF8eClient: ListKeysetsF8eClient
  val updateDescriptorBackupsF8eClient: UpdateDescriptorBackupsF8eClient
  val onboardFullAccountService: OnboardFullAccountService
  val onboardSoftwareAccountService: OnboardSoftwareAccountService
  val sekGenerator: SekGenerator
  val defaultAccountConfigService: AccountConfigService
  val delegatedDecryptionKeyService: DelegatedDecryptionKeyService
  val exportTransactionsService: ExportTransactionsService
  val electrumServerSettingProvider: ElectrumServerSettingProvider
  val extendedKeyGenerator: ExtendedKeyGenerator
  val f8eNetworkReachabilityService: F8eNetworkReachabilityService
  val fingerprintResetService: FingerprintResetService
  val fakeHardwareKeyStore: FakeHardwareKeyStore
  @get:W1 val w1FakeHardwareKeyStore: FakeHardwareKeyStore
  @get:W3 val w3FakeHardwareKeyStore: FakeHardwareKeyStore
  val fakeNfcCommands: BitkeyW1CommandsFake
  val fakeW3NfcCommands: BitkeyW3CommandsFake
  val featureFlagService: FeatureFlagService
  val fileDirectoryProvider: FileDirectoryProvider
  val fullAccountAuthKeyRotationService: FullAccountAuthKeyRotationService
  val fullAccountCloudBackupCreator: FullAccountCloudBackupCreator
  val cloudBackupRestorer: CloudBackupRestorer
  val csekDao: CsekDao
  val fundsRiskLossService: FundsLostRiskService
  val gettingStartedTaskDao: GettingStartedTaskDao
  val inheritanceService: InheritanceService
  val inheritanceUpsellService: InheritanceUpsellService
  val keyboxDao: KeyboxDao
  val keysetWalletProvider: KeysetWalletProvider
  val liteAccountCloudBackupCreator: LiteAccountCloudBackupCreator
  val lostAppAndCloudRecoveryService: LostAppAndCloudRecoveryService
  val createLiteAccountService: CreateLiteAccountService
  val loggerInitializer: LoggerInitializer
  val messageSigner: MessageSigner
  val mobilePayService: MobilePayService
  val mobilePaySigningF8eClient: MobilePaySigningF8eClient
  val networkingDebugService: NetworkingDebugService
  val notificationTouchpointF8eClient: NotificationTouchpointF8eClient
  val onboardAccountService: OnboardAccountService
  val onboardingAppKeyKeystore: OnboardingAppKeyKeystore
  val onboardingKeyboxHwAuthPublicKeyDao: OnboardingKeyboxHardwareKeysDao
  val pairingTransactionProvider: PairingTransactionProvider
  val partnershipPurchaseService: PartnershipPurchaseService
  val partnershipTransactionsService: PartnershipTransactionsService
  val pushNotificationPermissionStatusProvider: PushNotificationPermissionStatusProvider
  val recoveryDao: RecoveryDao
  val recoveryStatusService: RecoveryStatusService
  val relationshipsCodeBuilder: RelationshipsCodeBuilder
  val relationshipsCrypto: RelationshipsCrypto
  val relationshipsCryptoFake: RelationshipsCryptoFake
  val relationshipsDao: RelationshipsDao
  val relationshipsEnrollmentAuthenticationDao: RelationshipsEnrollmentAuthenticationDao
  val relationshipsF8eClientProvider: RelationshipsF8eClientProvider
  val relationshipsKeysRepository: RelationshipsKeysRepository
  val relationshipsService: RelationshipsService
  val secp256k1KeyGenerator: Secp256k1KeyGenerator
  val secureStoreFactory: EncryptedKeyValueStoreFactory
  val sharingManager: SharingManagerFake
  val socRecChallengeRepository: SocRecChallengeRepository
  val socRecF8eClientProvider: SocRecF8eClientProvider
  val socRecService: SocRecService
  val socRecStartedChallengeAuthenticationDao: SocRecStartedChallengeAuthenticationDao
  val socRecStartedChallengeDao: SocRecStartedChallengeDao
  val softwareWalletIsEnabledFeatureFlag: SoftwareWalletIsEnabledFeatureFlag
  val softwareWalletSigningService: SoftwareWalletSigningService
  val speedUpTransactionService: SpeedUpTransactionService
  val spendingWalletProvider: SpendingWalletProvider
  val sweepDataStateMachine: SweepDataStateMachine
  val updateDelayNotifyPeriodForTestingApi: UpdateDelayNotifyPeriodForTestingApi
  val utxoConsolidationService: UtxoConsolidationService
  val writableCloudStoreAccountRepository: WritableCloudStoreAccountRepository
  val bitcoinFeeRateEstimator: BitcoinFeeRateEstimator
  val bitcoinTransactionFeeEstimator: BitcoinTransactionFeeEstimator
  val metricTrackerService: MetricTrackerService
  val descriptorBackupService: DescriptorBackupService
  val onboardingKeyboxSealedSsekDao: OnboardingKeyboxSealedSsekDao
  val chaincodeDelegationFeatureFlag: ChaincodeDelegationFeatureFlag
  val onboardingCanUseKeyboxKeysetsFeatureFlag: OnboardingCanUseKeyboxKeysetsFeatureFlag
  val privateWalletMigrationDao: PrivateWalletMigrationDao
  val utxoMaxConsolidationCountFeatureFlag: UtxoMaxConsolidationCountFeatureFlag
  val updateToPrivateWalletOnRecoveryFeatureFlag: UpdateToPrivateWalletOnRecoveryFeatureFlag
  val bdk2FeatureFlag: Bdk2FeatureFlag
  val speedUpTransactionFeatureFlag: SpeedUpTransactionFeatureFlag
  val onboardingCompletionDao: OnboardingCompletionDao
  val sharedCloudBackupsFeatureFlag: SharedCloudBackupsFeatureFlag
  val transactionNotesFeatureFlag: TransactionNotesFeatureFlag
  val walletMetadataServerBackupService: WalletMetadataServerBackupService
  val walletMetadataBackupF8eClient: WalletMetadataBackupF8eClient
  val jvmInternetConnectionChecker: InternetConnectionCheckerImpl
  val networkReachabilityProvider: NetworkReachabilityProvider
  val appFunctionalityService: AppFunctionalityService
  val firmwareDataService: FirmwareDataService
  val firmwareDeviceInfoDao: FirmwareDeviceInfoDao
  val memfaultClientMock: MemfaultClientMock
  val notificationsPreferencesCachedProvider: NotificationsPreferencesCachedProvider
  val securityActionsService: SecurityActionsService
  val migrationService: MigrationService
}
