package build.wallet.statemachine.settings.full

import androidx.compose.runtime.*
import bitkey.ui.framework.NavigatorPresenter
import bitkey.ui.screens.recoverychannels.RecoveryChannelSettingsScreen
import bitkey.ui.verification.TxVerificationPolicyProps
import bitkey.ui.verification.TxVerificationPolicyStateMachine
import build.wallet.bitkey.account.FullAccount
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.AppKeyWalletFeatureFlag
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.flags.PartnerCountryFeatureFlag
import build.wallet.partnerships.PartnerCountryPreference
import build.wallet.partnerships.PartnerCountryPreferenceRepository
import build.wallet.platform.config.AppVariant
import build.wallet.statemachine.biometric.BiometricSettingScreen
import build.wallet.statemachine.cloud.health.CloudBackupHealthDashboardScreen
import build.wallet.statemachine.coincontrol.labels.CoinLabelsUiProps
import build.wallet.statemachine.coincontrol.labels.CoinLabelsUiStateMachine
import build.wallet.statemachine.coincontrol.management.UtxoManagementUiProps
import build.wallet.statemachine.coincontrol.management.UtxoManagementUiStateMachine
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.dev.DebugMenuScreen
import build.wallet.statemachine.export.ExportToolsUiProps
import build.wallet.statemachine.export.ExportToolsUiStateMachine
import build.wallet.statemachine.inheritance.InheritanceManagementUiProps
import build.wallet.statemachine.inheritance.InheritanceManagementUiStateMachine
import build.wallet.statemachine.inheritance.ManagingInheritanceTab
import build.wallet.statemachine.money.currency.AppearancePreferenceProps
import build.wallet.statemachine.money.currency.AppearancePreferenceUiStateMachine
import build.wallet.statemachine.notifications.NotificationPreferencesProps
import build.wallet.statemachine.notifications.NotificationPreferencesProps.Source.Settings
import build.wallet.statemachine.notifications.NotificationPreferencesUiStateMachine
import build.wallet.statemachine.recovery.cloud.RotateAuthKeyUIOrigin
import build.wallet.statemachine.recovery.cloud.RotateAuthKeyUIStateMachine
import build.wallet.statemachine.recovery.cloud.RotateAuthKeyUIStateMachineProps
import build.wallet.statemachine.recovery.socrec.TrustedContactManagementScreen
import build.wallet.statemachine.settings.SettingsListUiProps
import build.wallet.statemachine.settings.SettingsListUiStateMachine
import build.wallet.statemachine.settings.country.PartnerCountryProps
import build.wallet.statemachine.settings.country.PartnerCountryUiStateMachine
import build.wallet.statemachine.settings.full.SettingsHomeUiStateMachineImpl.SettingsListState.*
import build.wallet.statemachine.settings.full.appkeywallet.AppKeyWalletUiProps
import build.wallet.statemachine.settings.full.appkeywallet.AppKeyWalletUiStateMachine
import build.wallet.statemachine.settings.full.electrum.CustomElectrumServerProps
import build.wallet.statemachine.settings.full.electrum.CustomElectrumServerSettingUiStateMachine
import build.wallet.statemachine.settings.full.feedback.FeedbackUiProps
import build.wallet.statemachine.settings.full.feedback.FeedbackUiStateMachine
import build.wallet.statemachine.settings.full.mobilepay.MobilePaySettingsUiProps
import build.wallet.statemachine.settings.full.mobilepay.MobilePaySettingsUiStateMachine
import build.wallet.statemachine.settings.helpcenter.HelpCenterUiProps
import build.wallet.statemachine.settings.helpcenter.HelpCenterUiStateMachine
import build.wallet.statemachine.settings.showDebugMenu
import build.wallet.statemachine.utxo.UtxoConsolidationProps
import build.wallet.statemachine.utxo.UtxoConsolidationUiStateMachine
import build.wallet.statemachine.walletmigration.PrivateWalletMigrationUiProps
import build.wallet.statemachine.walletmigration.PrivateWalletMigrationUiStateMachine
import build.wallet.ui.model.alert.ButtonAlertModel
import com.github.michaelbull.result.getOr

@BitkeyInject(ActivityScope::class)
class SettingsHomeUiStateMachineImpl(
  private val appVariant: AppVariant,
  private val mobilePaySettingsUiStateMachine: MobilePaySettingsUiStateMachine,
  private val notificationPreferencesUiStateMachine: NotificationPreferencesUiStateMachine,
  private val appearancePreferenceUiStateMachine: AppearancePreferenceUiStateMachine,
  private val customElectrumServerSettingUiStateMachine: CustomElectrumServerSettingUiStateMachine,
  private val feedbackUiStateMachine: FeedbackUiStateMachine,
  private val helpCenterUiStateMachine: HelpCenterUiStateMachine,
  private val settingsListUiStateMachine: SettingsListUiStateMachine,
  private val rotateAuthKeyUIStateMachine: RotateAuthKeyUIStateMachine,
  private val navigatorPresenter: NavigatorPresenter,
  private val utxoConsolidationUiStateMachine: UtxoConsolidationUiStateMachine,
  private val inheritanceManagementUiStateMachine: InheritanceManagementUiStateMachine,
  private val exportToolsUiStateMachine: ExportToolsUiStateMachine,
  private val transactionVerificationPolicyStateMachine: TxVerificationPolicyStateMachine,
  private val privateWalletMigrationUiStateMachine: PrivateWalletMigrationUiStateMachine,
  private val appKeyWalletFeatureFlag: AppKeyWalletFeatureFlag,
  private val appKeyWalletUiStateMachine: AppKeyWalletUiStateMachine,
  private val partnerCountryUiStateMachine: PartnerCountryUiStateMachine,
  private val partnerCountryFeatureFlag: PartnerCountryFeatureFlag,
  private val partnerCountryPreferenceRepository: PartnerCountryPreferenceRepository,
  private val coinControlFeatureFlag: CoinControlFeatureFlag,
  private val coinLabelsUiStateMachine: CoinLabelsUiStateMachine,
  private val utxoManagementUiStateMachine: UtxoManagementUiStateMachine,
) : SettingsHomeUiStateMachine {
  @Composable
  override fun model(props: SettingsHomeUiProps): ScreenModel {
    var state: SettingsListState by remember {
      mutableStateOf(props.settingsListState ?: ShowingAllSettingsUiState)
    }
    val appKeyWalletEnabled by remember { appKeyWalletFeatureFlag.flagValue() }.collectAsState()
    val partnerCountryEnabled by remember { partnerCountryFeatureFlag.flagValue() }.collectAsState()
    val coinControlEnabled by remember { coinControlFeatureFlag.flagValue() }.collectAsState()
    var partnerCountryPreference: PartnerCountryPreference by remember {
      mutableStateOf(PartnerCountryPreference.System)
    }
    LaunchedEffect(state) {
      if (state == ShowingAllSettingsUiState) {
        partnerCountryPreference = partnerCountryPreferenceRepository.get()
          .getOr(PartnerCountryPreference.System)
      }
    }

    return when (state) {
      is ShowingAllSettingsUiState -> {
        var alertModel: ButtonAlertModel? by remember { mutableStateOf(null) }

        ScreenModel(
          body =
            settingsListUiStateMachine.model(
              props =
                SettingsListUiProps(
                  onBack = props.onBack,
                  supportedRows =
                    setOfNotNull(
                      SettingsListUiProps.SettingsListRow.CustomElectrumServer {
                        state = ShowingCustomElectrumServerSettingsUiState
                      },
                      SettingsListUiProps.SettingsListRow.AppKeyWallet {
                        state = ShowingAppKeyWalletUiState
                      }.takeIf { appKeyWalletEnabled.value },
                      SettingsListUiProps.SettingsListRow.AppearancePreference {
                        state = ShowingAppearancePreferenceUiState
                      },
                      SettingsListUiProps.SettingsListRow.PartnerCountry {
                        state = ShowingPartnerCountryUiState
                      }.takeIf {
                        partnerCountryEnabled.value || partnerCountryPreference is PartnerCountryPreference.Selected
                      },
                      SettingsListUiProps.SettingsListRow.HelpCenter {
                        state = ShowingHelpCenterUiState
                      },
                      SettingsListUiProps.SettingsListRow.NotificationPreferences {
                        state = ShowingNotificationPreferencesUiState
                      },
                      SettingsListUiProps.SettingsListRow.MobilePay {
                        state = ShowingMobilePaySettingsUiState
                      },
                      SettingsListUiProps.SettingsListRow.ContactUs {
                        state = ShowingSendFeedbackUiState
                      },
                      SettingsListUiProps.SettingsListRow.TrustedContacts {
                        state = ShowingTrustedContactsUiState
                      },
                      SettingsListUiProps.SettingsListRow.RotateAuthKey {
                        state = ShowingRotateAuthKeyUiState
                      },
                      SettingsListUiProps.SettingsListRow.DebugMenu {
                        state = ShowingDebugMenuUiState
                      }.takeIf { appVariant.showDebugMenu },
                      SettingsListUiProps.SettingsListRow.UtxoConsolidation {
                        state = ShowingUtxoConsolidationUiState
                      }.takeIf { !coinControlEnabled.value },
                      SettingsListUiProps.SettingsListRow.UtxoManagement {
                        state = ShowingUtxoManagementUiState
                      }.takeIf { coinControlEnabled.value },
                      SettingsListUiProps.SettingsListRow.InheritanceManagement {
                        state = ShowingInheritanceUiState(ManagingInheritanceTab.Beneficiaries)
                      },
                      SettingsListUiProps.SettingsListRow.ExportTools {
                        state = ShowingExportToolsUiState
                      },
                      SettingsListUiProps.SettingsListRow.PrivateWalletMigration {
                        state = ShowingPrivateWalletMigrationUiState
                      }
                    ),
                  onShowAlert = { alertModel = it },
                  onDismissAlert = { alertModel = null },
                  isLiteAccount = false
                )
            ),
          statusBannerModel = props.homeStatusBannerModel,
          alertModel = alertModel
        )
      }

      is ShowingAppKeyWalletUiState ->
        appKeyWalletUiStateMachine.model(
          AppKeyWalletUiProps(
            account = props.account as FullAccount,
            onBack = { state = ShowingAllSettingsUiState }
          )
        )

      is ShowingMobilePaySettingsUiState ->
        mobilePaySettingsUiStateMachine.model(
          props = MobilePaySettingsUiProps(
            onBack = { state = ShowingAllSettingsUiState },
            account = props.account as FullAccount
          )
        )

      is ShowingNotificationPreferencesUiState ->
        notificationPreferencesUiStateMachine.model(
          NotificationPreferencesProps(
            accountId = props.account.accountId,
            onBack = { state = ShowingAllSettingsUiState },
            source = Settings,
            onComplete = { state = ShowingAllSettingsUiState },
            fullAccount = props.account as? FullAccount
          )
        )

      is ShowingRecoveryChannelsUiState ->
        navigatorPresenter.model(
          RecoveryChannelSettingsScreen(
            account = (props.account as FullAccount),
            origin = null
          ),
          onExit = {
            state = ShowingAllSettingsUiState
          }
        )

      is ShowingCustomElectrumServerSettingsUiState ->
        customElectrumServerSettingUiStateMachine.model(
          props =
            CustomElectrumServerProps(
              onBack = { state = ShowingAllSettingsUiState }
            )
        )

      is ShowingAppearancePreferenceUiState -> {
        appearancePreferenceUiStateMachine.model(
          props = AppearancePreferenceProps(
            onBack = { state = ShowingAllSettingsUiState }
          )
        )
      }

      is ShowingSendFeedbackUiState ->
        feedbackUiStateMachine.model(
          props =
            FeedbackUiProps(
              account = props.account,
              onBack = { state = ShowingAllSettingsUiState }
            )
        )

      is ShowingPartnerCountryUiState -> partnerCountryUiStateMachine.model(
        PartnerCountryProps(onBack = { state = ShowingAllSettingsUiState })
      )

      is ShowingHelpCenterUiState ->
        helpCenterUiStateMachine.model(
          props =
            HelpCenterUiProps(
              onBack = { state = ShowingAllSettingsUiState }
            )
        )

      is ShowingTrustedContactsUiState ->
        navigatorPresenter.model(
          initialScreen = TrustedContactManagementScreen(
            account = props.account as FullAccount,
            inviteCode = null,
            onExit = { state = ShowingAllSettingsUiState }
          ),
          onExit = { state = ShowingAllSettingsUiState }
        )

      is ShowingCloudBackupHealthUiState -> navigatorPresenter.model(
        CloudBackupHealthDashboardScreen(
          account = props.account as FullAccount,
          origin = null
        ),
        onExit = {
          state = ShowingAllSettingsUiState
        }
      )

      is ShowingRotateAuthKeyUiState ->
        rotateAuthKeyUIStateMachine.model(
          RotateAuthKeyUIStateMachineProps(
            account = props.account as FullAccount,
            origin = RotateAuthKeyUIOrigin.Settings(
              onBack = { state = ShowingAllSettingsUiState }
            )
          )
        )

      is ShowingDebugMenuUiState -> navigatorPresenter.model(
        initialScreen = DebugMenuScreen,
        onExit = { state = ShowingAllSettingsUiState }
      )
      ShowingBiometricSettingUiState -> navigatorPresenter.model(
        initialScreen = BiometricSettingScreen(
          fullAccount = (props.account as FullAccount),
          origin = null
        ),
        onExit = {
          state = ShowingAllSettingsUiState
        }
      )
      is ShowingUtxoConsolidationUiState -> utxoConsolidationUiStateMachine.model(
        UtxoConsolidationProps(
          account = props.account as FullAccount,
          onConsolidationSuccess = props.onBack,
          onBack = {
            state = ShowingAllSettingsUiState
          }
        )
      )
      is ShowingCoinLabelsUiState -> coinLabelsUiStateMachine.model(
        CoinLabelsUiProps(onBack = { state = ShowingUtxoManagementUiState })
      )
      is ShowingUtxoManagementUiState -> utxoManagementUiStateMachine.model(
        UtxoManagementUiProps(
          account = props.account as FullAccount,
          onBack = { state = ShowingAllSettingsUiState },
          onConsolidationSuccess = props.onBack,
          onShowLabels = { state = ShowingCoinLabelsUiState }
        )
      )
      is ShowingInheritanceUiState -> inheritanceManagementUiStateMachine.model(
        props = InheritanceManagementUiProps(
          account = props.account as FullAccount,
          selectedTab = (state as ShowingInheritanceUiState).selectedTab,
          onBack = { state = ShowingAllSettingsUiState },
          onGoToUtxoConsolidation = { state = ShowingUtxoConsolidationUiState }
        )
      )
      is ShowingExportToolsUiState -> exportToolsUiStateMachine.model(
        ExportToolsUiProps(
          onBack = { state = ShowingAllSettingsUiState }
        )
      )

      is ShowingTransactionVerificationPolicyState -> {
        transactionVerificationPolicyStateMachine.model(
          TxVerificationPolicyProps(
            account = props.account as FullAccount,
            onExit = props.onBack
          )
        )
      }

      is ShowingPrivateWalletMigrationUiState -> {
        privateWalletMigrationUiStateMachine.model(
          PrivateWalletMigrationUiProps(
            account = props.account as FullAccount,
            onMigrationComplete = { state = ShowingAllSettingsUiState },
            onExit = { state = ShowingAllSettingsUiState }
          )
        )
      }
    }
  }

  sealed interface SettingsListState {
    /**
     * Showing home of all settings.
     */
    data object ShowingAllSettingsUiState : SettingsListState

    data object ShowingAppKeyWalletUiState : SettingsListState

    /**
     * Showing settings for Mobile Pay.
     */
    data object ShowingMobilePaySettingsUiState : SettingsListState

    /**
     * Showing notification preferences for transactions and marketing
     */
    data object ShowingNotificationPreferencesUiState : SettingsListState

    /**
     * Showing recovery channel configuration
     */
    data object ShowingRecoveryChannelsUiState : SettingsListState

    /**
     * Showing settings for custom Electrum server
     */
    data object ShowingCustomElectrumServerSettingsUiState : SettingsListState

    data object ShowingAppearancePreferenceUiState : SettingsListState

    data object ShowingPartnerCountryUiState : SettingsListState

    data object ShowingSendFeedbackUiState : SettingsListState

    data object ShowingHelpCenterUiState : SettingsListState

    data object ShowingTrustedContactsUiState : SettingsListState

    data object ShowingCloudBackupHealthUiState : SettingsListState

    /**
     * Showing the UI for rotating the app auth key,
     * removing access from other mobile devices.
     */
    data object ShowingRotateAuthKeyUiState : SettingsListState

    data object ShowingDebugMenuUiState : SettingsListState

    data object ShowingBiometricSettingUiState : SettingsListState

    data object ShowingUtxoConsolidationUiState : SettingsListState

    /** Showing label management, opened from UTXO Management's Labels row. */
    data object ShowingCoinLabelsUiState : SettingsListState

    /** Showing consolidation and coin control, while coin control is available. */
    data object ShowingUtxoManagementUiState : SettingsListState

    data class ShowingInheritanceUiState(
      val selectedTab: ManagingInheritanceTab,
    ) : SettingsListState

    data object ShowingExportToolsUiState : SettingsListState

    /**
     * Showing the UI for toggling/changing the Transaction Verification Policy.
     */
    data object ShowingTransactionVerificationPolicyState : SettingsListState

    /**
     * Showing the UI for private wallet migration.
     */
    data object ShowingPrivateWalletMigrationUiState : SettingsListState
  }
}
