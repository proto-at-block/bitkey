package build.wallet.database

import app.cash.sqldelight.ColumnAdapter
import app.cash.sqldelight.EnumColumnAdapter
import app.cash.sqldelight.db.SqlDriver
import build.wallet.bitcoin.metadata.UtxoLabelId
import build.wallet.bitcoin.metadata.WalletMetadataAccountId
import build.wallet.bitcoin.transactions.BitcoinTransactionId
import build.wallet.analytics.v1.Event
import build.wallet.bitkey.inheritance.InheritanceMaterialHash
import build.wallet.bitkey.relationships.TrustedContactRole
import build.wallet.database.adapters.*
import build.wallet.database.adapters.bitkey.*
import build.wallet.database.sqldelight.*
import build.wallet.di.AppScope
import build.wallet.di.BitkeyInject
import build.wallet.money.currency.code.IsoCurrencyTextCode
import build.wallet.partnerships.PartnerId
import build.wallet.partnerships.PartnershipTransactionId
import build.wallet.recovery.sweep.round.SweepId
import build.wallet.sqldelight.SqlDriverFactory
import build.wallet.sqldelight.adapter.ByteStringColumnAdapter
import build.wallet.sqldelight.adapter.InstantAsIso8601ColumnAdapter
import build.wallet.sqldelight.adapter.WireColumnAdapter
import build.wallet.sqldelight.withLogging
import kotlinx.coroutines.*
import kotlinx.datetime.Instant

// These legacy columns intentionally persist Instants as epoch-ms Longs.
// Swapping adapters would change on-disk encoding and requires a migration.
@Suppress("DEPRECATION")
private val legacyInstantAsEpochMillisecondsColumnAdapter: ColumnAdapter<Instant, Long> =
  build.wallet.sqldelight.adapter.InstantAsEpochMillisecondsColumnAdapter

private val walletMetadataAccountIdColumnAdapter =
  DelegatedColumnAdapter(::WalletMetadataAccountId, WalletMetadataAccountId::value)

private val bitcoinTransactionIdColumnAdapter =
  DelegatedColumnAdapter(::BitcoinTransactionId, BitcoinTransactionId::value)

private val utxoLabelIdColumnAdapter = DelegatedColumnAdapter(::UtxoLabelId, UtxoLabelId::value)

private val sweepIdColumnAdapter = DelegatedColumnAdapter(::SweepId, SweepId::value)

@BitkeyInject(AppScope::class)
class BitkeyDatabaseProviderImpl(
  sqlDriverFactory: SqlDriverFactory,
  appScope: CoroutineScope,
) : BitkeyDatabaseProvider {
  constructor(sqlDriverFactory: SqlDriverFactory) :
    this(sqlDriverFactory, CoroutineScope(SupervisorJob()))

  private val database: Deferred<BitkeyDatabase> =
    appScope.async(Dispatchers.IO, CoroutineStart.LAZY) {
      val driver = sqlDriverFactory
        .createDriver(
          dataBaseName = "bitkey.db",
          dataBaseSchema = BitkeyDatabase.Schema
        )
        .withLogging(tag = "BitkeyDatabase")
      createDatabase(driver)
    }

  override suspend fun database(): BitkeyDatabase {
    return database.await()
  }

  private fun createDatabase(driver: SqlDriver): BitkeyDatabase {
    return BitkeyDatabase(
      driver = driver,
      liteAccountEntityAdapter =
        LiteAccountEntity.Adapter(
          accountIdAdapter = LiteAccountIdColumnAdapter,
          appRecoveryAuthKeyAdapter = PublicKeyColumnAdapter(),
          bitcoinNetworkTypeAdapter = EnumColumnAdapter(),
          f8eEnvironmentAdapter = F8eEnvironmentColumnAdapter
        ),
      activeLiteAccountEntityAdapter =
        ActiveLiteAccountEntity.Adapter(
          accountIdAdapter = LiteAccountIdColumnAdapter
        ),
      onboardingLiteAccountEntityAdapter =
        OnboardingLiteAccountEntity.Adapter(
          accountIdAdapter = LiteAccountIdColumnAdapter
        ),
      fullAccountEntityAdapter =
        FullAccountEntity.Adapter(
          accountIdAdapter = FullAccountIdColumnAdapter
        ),
      activeFullAccountEntityAdapter =
        ActiveFullAccountEntity.Adapter(
          accountIdAdapter = FullAccountIdColumnAdapter
        ),
      onboardingFullAccountEntityAdapter =
        OnboardingFullAccountEntity.Adapter(
          accountIdAdapter = FullAccountIdColumnAdapter
        ),
      softwareAccountEntityAdapter =
        SoftwareAccountEntity.Adapter(
          accountIdAdapter = SoftwareAccountIdColumnAdapter,
          bitcoinNetworkTypeAdapter = EnumColumnAdapter(),
          f8eEnvironmentAdapter = F8eEnvironmentColumnAdapter
        ),
      activeSoftwareAccountEntityAdapter =
        ActiveSoftwareAccountEntity.Adapter(
          accountIdAdapter = SoftwareAccountIdColumnAdapter
        ),
      onboardingSoftwareAccountEntityAdapter =
        OnboardingSoftwareAccountEntity.Adapter(
          accountIdAdapter = SoftwareAccountIdColumnAdapter,
          appGlobalAuthKeyAdapter = PublicKeyColumnAdapter(),
          appRecoveryAuthKeyAdapter = PublicKeyColumnAdapter()
        ),
      keyboxEntityAdapter =
        KeyboxEntity.Adapter(
          accountIdAdapter = FullAccountColumnAdapter,
          networkTypeAdapter = EnumColumnAdapter(),
          hardwareTypeAdapter = HardwareTypeColumnAdapter,
          f8eEnvironmentAdapter = F8eEnvironmentColumnAdapter,
          delayNotifyDurationAdapter = DurationColumnAdapter,
          appGlobalAuthKeyHwSignatureAdapter = AppGlobalAuthKeyHwSignatureColumnAdapter
        ),
      transactionDetailEntityAdapter = TransactionDetailEntity.Adapter(
        broadcastTimeAdapter = InstantAsIso8601ColumnAdapter,
        estimatedConfirmationTimeAdapter = InstantAsIso8601ColumnAdapter
      ),
      walletMetadataTransactionNoteEntityAdapter = WalletMetadataTransactionNoteEntity.Adapter(
        accountIdAdapter = walletMetadataAccountIdColumnAdapter,
        transactionIdAdapter = bitcoinTransactionIdColumnAdapter,
        createdAtAdapter = InstantAsIso8601ColumnAdapter,
        updatedAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      walletMetadataTransactionNoteTombstoneEntityAdapter =
        WalletMetadataTransactionNoteTombstoneEntity.Adapter(
          accountIdAdapter = walletMetadataAccountIdColumnAdapter,
          transactionIdAdapter = bitcoinTransactionIdColumnAdapter,
          deletedAtAdapter = InstantAsIso8601ColumnAdapter
        ),
      walletMetadataUtxoLabelEntityAdapter = WalletMetadataUtxoLabelEntity.Adapter(
        accountIdAdapter = walletMetadataAccountIdColumnAdapter,
        labelIdAdapter = utxoLabelIdColumnAdapter,
        createdAtAdapter = InstantAsIso8601ColumnAdapter,
        updatedAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      walletMetadataUtxoLabelTombstoneEntityAdapter =
        WalletMetadataUtxoLabelTombstoneEntity.Adapter(
          accountIdAdapter = walletMetadataAccountIdColumnAdapter,
          labelIdAdapter = utxoLabelIdColumnAdapter,
          deletedAtAdapter = InstantAsIso8601ColumnAdapter
        ),
      walletMetadataUtxoLabelAssignmentEntityAdapter =
        WalletMetadataUtxoLabelAssignmentEntity.Adapter(
          accountIdAdapter = walletMetadataAccountIdColumnAdapter,
          txidAdapter = bitcoinTransactionIdColumnAdapter,
          labelIdAdapter = utxoLabelIdColumnAdapter,
          updatedAtAdapter = InstantAsIso8601ColumnAdapter
        ),
      walletMetadataUtxoFreezeStateEntityAdapter = WalletMetadataUtxoFreezeStateEntity.Adapter(
        accountIdAdapter = walletMetadataAccountIdColumnAdapter,
        txidAdapter = bitcoinTransactionIdColumnAdapter,
        updatedAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      sweepRoundEntityAdapter = SweepRoundEntity.Adapter(
        sweepIdAdapter = sweepIdColumnAdapter,
        w3PayloadAdapter = ByteStringColumnAdapter,
        createdAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      sweepRoundTransactionEntityAdapter = SweepRoundTransactionEntity.Adapter(
        sweepIdAdapter = sweepIdColumnAdapter,
        inputTxidAdapter = bitcoinTransactionIdColumnAdapter,
        txidAdapter = bitcoinTransactionIdColumnAdapter,
        hardwarePubkeyAdapter = ByteStringColumnAdapter,
        hardwareSignatureAdapter = ByteStringColumnAdapter,
        broadcastAtAdapter = InstantAsIso8601ColumnAdapter,
        supersededAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      recoveryTransactionEntityAdapter = RecoveryTransactionEntity.Adapter(
        txidAdapter = bitcoinTransactionIdColumnAdapter,
        broadcastAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      eventEntityAdapter =
        EventEntity.Adapter(
          eventAdapter = WireColumnAdapter(Event.ADAPTER),
          f8eEnvironmentAdapter = F8eEnvironmentColumnAdapter
        ),
      gettingStartedTaskEntityAdapter =
        GettingStartedTaskEntity.Adapter(
          taskIdAdapter = EnumColumnAdapter(),
          taskStateAdapter = EnumColumnAdapter()
        ),
      exchangeRateEntityAdapter =
        ExchangeRateEntity.Adapter(
          fromCurrencyAdapter = IsoCurrencyTextCodeColumnAdapter,
          toCurrencyAdapter = IsoCurrencyTextCodeColumnAdapter,
          timeRetrievedAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
          f8eEnvironmentAdapter = F8eEnvironmentColumnAdapter
        ),
      historicalExchangeRateEntityAdapter =
        HistoricalExchangeRateEntity.Adapter(
          timeAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
          fromCurrencyAdapter = IsoCurrencyTextCodeColumnAdapter,
          toCurrencyAdapter = IsoCurrencyTextCodeColumnAdapter
        ),
      onboardingStepStateEntityAdapter =
        OnboardingStepStateEntity.Adapter(
          stepIdAdapter = EnumColumnAdapter(),
          stateAdapter = EnumColumnAdapter()
        ),
      appKeyBundleEntityAdapter =
        AppKeyBundleEntity.Adapter(
          globalAuthKeyAdapter = PublicKeyColumnAdapter(),
          recoveryAuthKeyAdapter = PublicKeyColumnAdapter(),
          spendingKeyAdapter = AppSpendingPublicKeyColumnAdapter
        ),
      hwKeyBundleEntityAdapter =
        HwKeyBundleEntity.Adapter(
          spendingKeyAdapter = HwSpendingPublicKeyColumnAdapter,
          authKeyAdapter = HwAuthPublicKeyColumnAdapter
        ),
      hardwareProvisionedAppKeyStatusEntityAdapter =
        HardwareProvisionedAppKeyStatusEntity.Adapter(
          hwAuthPubKeyAdapter = HwAuthPublicKeyColumnAdapter,
          appAuthPubKeyAdapter = PublicKeyColumnAdapter(),
          provisionedAtAdapter = InstantAsIso8601ColumnAdapter
        ),
      registerWatchAddressEntityAdapter =
        RegisterWatchAddressEntity.Adapter(
          addressAdapter = BitcoinAddressColumnAdapter,
          f8eEnvironmentAdapter = F8eEnvironmentColumnAdapter
        ),
      spendingKeysetEntityAdapter =
        SpendingKeysetEntity.Adapter(
          appKeyAdapter = AppSpendingPublicKeyColumnAdapter,
          hardwareKeyAdapter = HwSpendingPublicKeyColumnAdapter,
          serverKeyAdapter = F8eSpendingKeysetColumnAdapter
        ),
      activeServerRecoveryEntityAdapter =
        ActiveServerRecoveryEntity.Adapter(
          accountAdapter = FullAccountColumnAdapter,
          startTimeAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
          endTimeAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
          lostFactorAdapter = EnumColumnAdapter(),
          destinationAppGlobalAuthKeyAdapter = PublicKeyColumnAdapter(),
          destinationAppRecoveryAuthKeyAdapter = PublicKeyColumnAdapter(),
          destinationHardwareAuthKeyAdapter = HwAuthPublicKeyColumnAdapter
        ),
      localRecoveryAttemptEntityAdapter =
        LocalRecoveryAttemptEntity.Adapter(
          accountAdapter = FullAccountColumnAdapter,
          destinationAppGlobalAuthKeyAdapter = PublicKeyColumnAdapter(),
          destinationAppRecoveryAuthKeyAdapter = PublicKeyColumnAdapter(),
          destinationHardwareAuthKeyAdapter = HwAuthPublicKeyColumnAdapter,
          destinationAppSpendingKeyAdapter = AppSpendingPublicKeyColumnAdapter,
          destinationHardwareSpendingKeyAdapter = HwSpendingPublicKeyColumnAdapter,
          destinationHardwareSpendingKeyProofAdapter = HwSpendingKeyProofColumnAdapter,
          appGlobalAuthKeyHwSignatureAdapter = AppGlobalAuthKeyHwSignatureColumnAdapter,
          serverSpendingKeyAdapter = F8eSpendingKeysetColumnAdapter,
          lostFactorAdapter = EnumColumnAdapter(),
          sealedCsekAdapter = ByteStringColumnAdapter,
          sealedSsekAdapter = ByteStringColumnAdapter,
          originalAppGlobalAuthKeyAdapter = PublicKeyColumnAdapter(),
          sealedDdkAdapter = ByteStringColumnAdapter
        ),
      emailTouchpointEntityAdapter =
        EmailTouchpointEntity.Adapter(
          emailAdapter = EmailColumnAdapter
        ),
      spendingLimitEntityAdapter =
        SpendingLimitEntity.Adapter(
          limitAmountCurrencyAlphaCodeAdapter = IsoCurrencyTextCodeColumnAdapter,
          limitTimeZoneZoneIdAdapter = TimeZoneColumnAdapter
        ),
      fiatCurrencyPreferenceEntityAdapter =
        FiatCurrencyPreferenceEntity.Adapter(
          currencyAdapter = IsoCurrencyTextCodeColumnAdapter
        ),
      firmwareDeviceInfoEntityAdapter =
        FirmwareDeviceInfoEntity.Adapter(
          activeSlotAdapter = EnumColumnAdapter(),
          secureBootConfigAdapter = EnumColumnAdapter()
        ),
      mcuInfoDeviceEntityAdapter = McuInfoDeviceEntity.Adapter(
        mcuRoleAdapter = EnumColumnAdapter(),
        mcuNameAdapter = EnumColumnAdapter(),
        activeSlotAdapter = EnumColumnAdapter()
      ),
      fwupDataEntityAdapter =
        FwupDataEntity.Adapter(
          fwupModeAdapter = EnumColumnAdapter()
        ),
      defaultAccountConfigEntityAdapter = DefaultAccountConfigEntity.Adapter(
        bitcoinNetworkTypeAdapter = EnumColumnAdapter(),
        hardwareTypeAdapter = HardwareTypeColumnAdapter,
        f8eEnvironmentAdapter = F8eEnvironmentColumnAdapter,
        delayNotifyDurationAdapter = DurationColumnAdapter
      ),
      priorityPreferenceEntityAdapter =
        PriorityPreferenceEntity.Adapter(
          priorityAdapter = EnumColumnAdapter()
        ),
      bitcoinDisplayPreferenceEntityAdapter =
        BitcoinDisplayPreferenceEntity.Adapter(
          displayUnitAdapter = EnumColumnAdapter()
        ),
      fiatCurrencyEntityAdapter =
        FiatCurrencyEntity.Adapter(
          textCodeAdapter = IsoCurrencyTextCodeColumnAdapter
        ),
      protectedCustomerEntityAdapter =
        ProtectedCustomerEntity.Adapter(
          aliasAdapter = ProtectedCustomerAliasColumnAdapter,
          rolesAdapter = StringSetAdapter(
            DelegatedColumnAdapter(
              ::TrustedContactRole,
              TrustedContactRole::key
            )
          ),
          relationshipStatusAdapter = EnumColumnAdapter()
        ),
      trustedContactInvitationEntityAdapter =
        TrustedContactInvitationEntity.Adapter(
          trustedContactAliasAdapter = TrustedContactAliasColumnAdapter,
          expiresAtAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
          rolesAdapter = StringSetAdapter(
            DelegatedColumnAdapter(
              ::TrustedContactRole,
              TrustedContactRole::key
            )
          )
        ),
      trustedContactEntityAdapter =
        TrustedContactEntity.Adapter(
          trustedContactAliasAdapter = TrustedContactAliasColumnAdapter,
          authenticationStateAdapter = EnumColumnAdapter(),
          rolesAdapter = StringSetAdapter(
            DelegatedColumnAdapter(
              ::TrustedContactRole,
              TrustedContactRole::key
            )
          )
        ),
      socRecEnrollmentAuthenticationAdapter =
        SocRecEnrollmentAuthentication.Adapter(
          protectedCustomerEnrollmentPakeKeyAdapter =
            PublicKeyColumnAdapter(),
          pakeCodeAdapter = ByteStringColumnAdapter
        ),
      socRecStartedChallengeAuthenticationAdapter =
        SocRecStartedChallengeAuthentication.Adapter(
          protectedCustomerRecoveryPakeKeyAdapter =
            PublicKeyColumnAdapter(),
          pakeCodeAdapter = ByteStringColumnAdapter
        ),
      unendorsedTrustedContactEntityAdapter =
        UnendorsedTrustedContactEntity.Adapter(
          trustedContactAliasAdapter = TrustedContactAliasColumnAdapter,
          enrollmentPakeKeyAdapter = PublicKeyColumnAdapter(),
          enrollmentKeyConfirmationAdapter = ByteStringColumnAdapter,
          authenticationStateAdapter = EnumColumnAdapter(),
          rolesAdapter = StringSetAdapter(
            DelegatedColumnAdapter(
              ::TrustedContactRole,
              TrustedContactRole::key
            )
          )
        ),
      socRecKeysAdapter =
        SocRecKeys.Adapter(
          purposeAdapter = EnumColumnAdapter(),
          keyAdapter = PublicKeyColumnAdapter()
        ),
      networkReachabilityEventEntityAdapter =
        NetworkReachabilityEventEntity.Adapter(
          connectionAdapter = NetworkConnectionColumnAdapter,
          reachabilityAdapter = EnumColumnAdapter(),
          timestampAdapter = legacyInstantAsEpochMillisecondsColumnAdapter
        ),
      onboardingKeyboxHwAuthPublicKeyAdapter =
        OnboardingKeyboxHwAuthPublicKey.Adapter(
          hwAuthPublicKeyAdapter = HwAuthPublicKeyColumnAdapter,
          appGlobalAuthKeyHwSignatureAdapter = AppGlobalAuthKeyHwSignatureColumnAdapter
        ),
      authKeyRotationAttemptEntityAdapter =
        AuthKeyRotationAttemptEntity.Adapter(
          destinationAppGlobalAuthKeyAdapter = PublicKeyColumnAdapter(),
          destinationAppRecoveryAuthKeyAdapter = PublicKeyColumnAdapter(),
          destinationAppGlobalAuthKeyHwSignatureAdapter = AppGlobalAuthKeyHwSignatureColumnAdapter
        ),
      partnershipTransactionEntityAdapter = PartnershipTransactionEntity.Adapter(
        partnerIdAdapter = DelegatedColumnAdapter(::PartnerId, PartnerId::value),
        transactionIdAdapter = DelegatedColumnAdapter(
          ::PartnershipTransactionId,
          PartnershipTransactionId::value
        ),
        fiatCurrencyAdapter = DelegatedColumnAdapter(
          ::IsoCurrencyTextCode,
          IsoCurrencyTextCode::code
        ),
        typeAdapter = EnumColumnAdapter(),
        statusAdapter = EnumColumnAdapter(),
        createdAdapter = InstantAsIso8601ColumnAdapter,
        updatedAdapter = InstantAsIso8601ColumnAdapter
      ),
      coachmarkEntityAdapter = CoachmarkEntity.Adapter(
        idAdapter = CoachmarkIdentifierColumnAdapter,
        expirationAdapter = legacyInstantAsEpochMillisecondsColumnAdapter
      ),
      softwareKeyboxEntityAdapter = SoftwareKeyboxEntity.Adapter(
        accountIdAdapter = SoftwareAccountIdColumnAdapter,
        appGlobalAuthKeyAdapter = PublicKeyColumnAdapter(),
        appRecoveryAuthKeyAdapter = PublicKeyColumnAdapter()
      ),
      securityRecommendationInteractionEntityAdapter =
        SecurityRecommendationInteractionEntity.Adapter(
          interactionStatusAdapter = EnumColumnAdapter(),
          lastInteractedAtAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
          lastRecommendationTriggeredAtAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
          recordUpdatedAtAdapter = legacyInstantAsEpochMillisecondsColumnAdapter
        ),
      delayNotifyConfigurationEntityAdapter = DelayNotifyConfigurationEntity.Adapter(
        accountIdAdapter = FullAccountIdColumnAdapter
      ),
      inheritanceDataEntityAdapter = InheritanceDataEntity.Adapter(
        lastSyncHashAdapter = DelegatedColumnAdapter(
          ::InheritanceMaterialHash,
          InheritanceMaterialHash::value
        )
          .then(DelegatedColumnAdapter(Long::toInt, Int::toLong)),
        lastSyncTimestampAdapter = legacyInstantAsEpochMillisecondsColumnAdapter
      ),
      pendingBenefactorClaimEntityAdapter = PendingBenefactorClaimEntity.Adapter(
        claimIdAdapter = InheritanceClaimIdColumnAdapter,
        relationshipIdAdapter = RelationshipIdColumnAdapter,
        delayEndTimeAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
        delayStartTimeAdapter = legacyInstantAsEpochMillisecondsColumnAdapter
      ),
      pendingBeneficiaryClaimEntityAdapter = PendingBeneficiaryClaimEntity.Adapter(
        claimIdAdapter = InheritanceClaimIdColumnAdapter,
        relationshipIdAdapter = RelationshipIdColumnAdapter,
        delayEndTimeAdapter = legacyInstantAsEpochMillisecondsColumnAdapter,
        delayStartTimeAdapter = legacyInstantAsEpochMillisecondsColumnAdapter
      ),
      mobileMetricEntityAdapter = MobileMetricEntity.Adapter(
        lastUpdatedAdapter = InstantAsIso8601ColumnAdapter
      ),
      walletBalanceEntityAdapter = WalletBalanceEntity.Adapter(
        dateAdapter = InstantAsIso8601ColumnAdapter,
        rangeAdapter = EnumColumnAdapter(),
        cachedAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      hardwareUnlockMethodsAdapter = HardwareUnlockMethods.Adapter(
        unlockMethodAdapter = EnumColumnAdapter(),
        createdAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      chartRangePreferenceEntityAdapter = ChartRangePreferenceEntity.Adapter(
        timeScaleAdapter = EnumColumnAdapter()
      ),
      txVerificationPolicyEntityAdapter = TxVerificationPolicyEntity.Adapter(
        thresholdCurrencyAlphaCodeAdapter = IsoCurrencyTextCodeColumnAdapter
      ),
      recoverySpendingKeysetEntityAdapter = RecoverySpendingKeysetEntity.Adapter(
        appKeyAdapter = AppSpendingPublicKeyColumnAdapter,
        hardwareKeyAdapter = HwSpendingPublicKeyColumnAdapter,
        serverKeyAdapter = F8eSpendingKeysetColumnAdapter,
        networkTypeAdapter = EnumColumnAdapter()
      ),
      pendingPrivilegedActionsEntityAdapter = PendingPrivilegedActionsEntity.Adapter(
        typeAdapter = EnumColumnAdapter(),
        strategyAdapter = EnumColumnAdapter()
      ),
      grantEntityAdapter = GrantEntity.Adapter(
        actionAdapter = EnumColumnAdapter(),
        createdAtAdapter = InstantAsIso8601ColumnAdapter
      ),
      privateWalletMigrationEntityAdapter = PrivateWalletMigrationEntity.Adapter(
        newHardwareKeyAdapter = HwSpendingPublicKeyColumnAdapter,
        newHardwareKeyProofAdapter = HwSpendingKeyProofColumnAdapter,
        newAppKeyAdapter = AppSpendingPublicKeyColumnAdapter,
        newServerKeyAdapter = F8eSpendingKeysetColumnAdapter
      ),
      w3UpgradeMigrationEntityAdapter = W3UpgradeMigrationEntity.Adapter(
        newHardwareKeyAdapter = HwSpendingPublicKeyColumnAdapter,
        newHardwareKeyProofAdapter = HwSpendingKeyProofColumnAdapter,
        newAppKeyAdapter = AppSpendingPublicKeyColumnAdapter,
        newServerKeyAdapter = F8eSpendingKeysetColumnAdapter,
        sealedSsekForDecryptionAdapter = ByteStringColumnAdapter,
        pendingAppGlobalAuthKeyAdapter = PublicKeyColumnAdapter(),
        pendingAppRecoveryAuthKeyAdapter = PublicKeyColumnAdapter(),
        pendingAppGlobalAuthKeyHwSignatureAdapter = AppGlobalAuthKeyHwSignatureColumnAdapter,
        pendingHwAuthPublicKeyAdapter = HwAuthPublicKeyColumnAdapter,
        preRotationAppGlobalAuthKeyAdapter = PublicKeyColumnAdapter(),
        preRotationHwAuthPublicKeyAdapter = HwAuthPublicKeyColumnAdapter
      )
    )
  }
}
