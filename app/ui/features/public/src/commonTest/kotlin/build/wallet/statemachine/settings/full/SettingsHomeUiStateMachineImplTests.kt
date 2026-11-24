package build.wallet.statemachine.settings.full

import bitkey.ui.framework.NavigatorModelFake
import bitkey.ui.framework.NavigatorPresenterFake
import bitkey.ui.verification.TxVerificationPolicyProps
import bitkey.ui.verification.TxVerificationPolicyStateMachine
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.flags.AppKeyWalletFeatureFlag
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.flags.PartnerCountryFeatureFlag
import build.wallet.partnerships.PartnerCountryPreference
import build.wallet.partnerships.PartnerCountryPreferenceRepositoryFake
import app.cash.turbine.ReceiveTurbine
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.BodyModelMock
import build.wallet.statemachine.ui.awaitUntilScreenWithBody
import build.wallet.platform.config.AppVariant
import build.wallet.statemachine.BodyStateMachineMock
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.coincontrol.labels.CoinLabelsUiProps
import build.wallet.statemachine.coincontrol.labels.CoinLabelsUiStateMachine
import build.wallet.statemachine.coincontrol.management.UtxoManagementUiProps
import build.wallet.statemachine.coincontrol.management.UtxoManagementUiStateMachine
import build.wallet.statemachine.core.test
import build.wallet.statemachine.export.ExportToolsUiProps
import build.wallet.statemachine.export.ExportToolsUiStateMachine
import build.wallet.statemachine.inheritance.InheritanceManagementUiProps
import build.wallet.statemachine.inheritance.InheritanceManagementUiStateMachine
import build.wallet.statemachine.inheritance.ManagingInheritanceTab
import build.wallet.statemachine.money.currency.AppearancePreferenceProps
import build.wallet.statemachine.money.currency.AppearancePreferenceUiStateMachine
import build.wallet.statemachine.notifications.NotificationPreferencesProps
import build.wallet.statemachine.notifications.NotificationPreferencesUiStateMachine
import build.wallet.statemachine.recovery.cloud.RotateAuthKeyUIOrigin
import build.wallet.statemachine.recovery.cloud.RotateAuthKeyUIStateMachine
import build.wallet.statemachine.recovery.cloud.RotateAuthKeyUIStateMachineProps
import build.wallet.statemachine.recovery.socrec.TrustedContactManagementScreen
import build.wallet.statemachine.settings.SettingsListUiProps
import build.wallet.statemachine.settings.SettingsListUiProps.SettingsListRow.DebugMenu
import build.wallet.statemachine.settings.SettingsListUiStateMachine
import build.wallet.statemachine.settings.country.PartnerCountryProps
import build.wallet.statemachine.settings.country.PartnerCountryUiStateMachine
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
import build.wallet.statemachine.status.StatusBannerModelMock
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.utxo.UtxoConsolidationProps
import build.wallet.statemachine.utxo.UtxoConsolidationUiStateMachine
import build.wallet.statemachine.walletmigration.PrivateWalletMigrationUiProps
import build.wallet.statemachine.walletmigration.PrivateWalletMigrationUiStateMachine
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf

class SettingsHomeUiStateMachineImplTests : FunSpec({

  val propsOnBackCalls = turbines.create<Unit>("props onBack calls")

  val props =
    SettingsHomeUiProps(
      account = FullAccountMock,
      settingsListState = null,
      homeStatusBannerModel = null,
      onBack = { propsOnBackCalls.add(Unit) }
    )

  val navigatorPresenter = NavigatorPresenterFake()
  val appKeyWalletFeatureFlag = AppKeyWalletFeatureFlag(FeatureFlagDaoFake())
  val partnerCountryFeatureFlag = PartnerCountryFeatureFlag(FeatureFlagDaoFake())
  val partnerCountryRepository = PartnerCountryPreferenceRepositoryFake()
  val coinControlFeatureFlag = CoinControlFeatureFlag(FeatureFlagDaoFake())

  beforeTest {
    appKeyWalletFeatureFlag.reset()
    coinControlFeatureFlag.reset()
    partnerCountryFeatureFlag.setFlagValue(BooleanFlag(true))
    partnerCountryRepository.reset()
  }

  fun stateMachine(appVariant: AppVariant = AppVariant.Customer) =
    SettingsHomeUiStateMachineImpl(
      appVariant = appVariant,
      partnerCountryUiStateMachine = object : PartnerCountryUiStateMachine,
        ScreenStateMachineMock<PartnerCountryProps>("partner-country") {},
      mobilePaySettingsUiStateMachine = object : MobilePaySettingsUiStateMachine,
        ScreenStateMachineMock<MobilePaySettingsUiProps>("mobile-txn") {},
      notificationPreferencesUiStateMachine = object : NotificationPreferencesUiStateMachine,
        ScreenStateMachineMock<NotificationPreferencesProps>("notifications-preferences") {},
      appearancePreferenceUiStateMachine = object : AppearancePreferenceUiStateMachine,
        ScreenStateMachineMock<AppearancePreferenceProps>("currency-preference") {},
      customElectrumServerSettingUiStateMachine = object :
        CustomElectrumServerSettingUiStateMachine,
        ScreenStateMachineMock<CustomElectrumServerProps>("custom-electrum-server") {},
      feedbackUiStateMachine = object : FeedbackUiStateMachine,
        ScreenStateMachineMock<FeedbackUiProps>("feedback") {},
      helpCenterUiStateMachine = object : HelpCenterUiStateMachine,
        ScreenStateMachineMock<HelpCenterUiProps>("help-center") {},
      settingsListUiStateMachine = object : SettingsListUiStateMachine,
        BodyStateMachineMock<SettingsListUiProps>("settings-list") {},
      rotateAuthKeyUIStateMachine = object : RotateAuthKeyUIStateMachine,
        ScreenStateMachineMock<RotateAuthKeyUIStateMachineProps>("rotate-auth-key") {},
      navigatorPresenter = navigatorPresenter,
      utxoConsolidationUiStateMachine = object : UtxoConsolidationUiStateMachine,
        ScreenStateMachineMock<UtxoConsolidationProps>("utxo-consolidation") {},
      inheritanceManagementUiStateMachine = object : InheritanceManagementUiStateMachine,
        ScreenStateMachineMock<InheritanceManagementUiProps>("inheritance-management") {},
      exportToolsUiStateMachine = object : ExportToolsUiStateMachine,
        ScreenStateMachineMock<ExportToolsUiProps>("export-tools") {},
      transactionVerificationPolicyStateMachine = object : TxVerificationPolicyStateMachine,
        ScreenStateMachineMock<TxVerificationPolicyProps>(
          "tx-verification-policy"
        ) {},
      privateWalletMigrationUiStateMachine = object : PrivateWalletMigrationUiStateMachine,
        ScreenStateMachineMock<PrivateWalletMigrationUiProps>(
          "private-wallet-migration"
        ) {},
      appKeyWalletFeatureFlag = appKeyWalletFeatureFlag,
      partnerCountryFeatureFlag = partnerCountryFeatureFlag,
      partnerCountryPreferenceRepository = partnerCountryRepository,
      appKeyWalletUiStateMachine = object : AppKeyWalletUiStateMachine,
        ScreenStateMachineMock<AppKeyWalletUiProps>("app-key-wallet") {},
      coinControlFeatureFlag = coinControlFeatureFlag,
      coinLabelsUiStateMachine = object : CoinLabelsUiStateMachine,
        ScreenStateMachineMock<CoinLabelsUiProps>("coin-labels") {},
      utxoManagementUiStateMachine = object : UtxoManagementUiStateMachine,
        ScreenStateMachineMock<UtxoManagementUiProps>("utxo-management") {}
    )

  test("onBack calls props onBack") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        onBack()
      }
      propsOnBackCalls.awaitItem()
    }
  }

  test("settings list") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows
          .map { it::class }.toSet()
          .shouldBe(
            setOf(
              SettingsListUiProps.SettingsListRow.CustomElectrumServer::class,
              SettingsListUiProps.SettingsListRow.AppearancePreference::class,
              SettingsListUiProps.SettingsListRow.PartnerCountry::class,
              SettingsListUiProps.SettingsListRow.HelpCenter::class,
              SettingsListUiProps.SettingsListRow.MobilePay::class,
              SettingsListUiProps.SettingsListRow.NotificationPreferences::class,
              SettingsListUiProps.SettingsListRow.ContactUs::class,
              SettingsListUiProps.SettingsListRow.TrustedContacts::class,
              SettingsListUiProps.SettingsListRow.RotateAuthKey::class,
              SettingsListUiProps.SettingsListRow.InheritanceManagement::class,
              SettingsListUiProps.SettingsListRow.UtxoConsolidation::class,
              SettingsListUiProps.SettingsListRow.ExportTools::class,
              SettingsListUiProps.SettingsListRow.PrivateWalletMigration::class
            )
          )
      }
    }
  }

  test("partner country stays hidden before rollout when no override exists") {
    partnerCountryFeatureFlag.setFlagValue(BooleanFlag(false))
    stateMachine().test(props) {
      awaitPartnerCountryRow(visible = false)
    }
  }

  test("partner country responds to live rollout flag updates") {
    partnerCountryFeatureFlag.setFlagValue(BooleanFlag(false))
    stateMachine().test(props) {
      awaitPartnerCountryRow(visible = false)
      partnerCountryFeatureFlag.setFlagValue(BooleanFlag(true))
      awaitPartnerCountryRow(visible = true)
      partnerCountryFeatureFlag.setFlagValue(BooleanFlag(false))
      awaitPartnerCountryRow(visible = false)
    }
  }

  test("an existing override can be reset even when rollout is disabled") {
    partnerCountryFeatureFlag.setFlagValue(BooleanFlag(false))
    partnerCountryRepository.preference = PartnerCountryPreference.Selected("GB")
    stateMachine().test(props) {
      awaitPartnerCountryRow(visible = true).supportedRows
        .first { row -> row is SettingsListUiProps.SettingsListRow.PartnerCountry }.onClick()
      awaitBodyMock<PartnerCountryProps> {
        partnerCountryRepository.preference = PartnerCountryPreference.System
        onBack()
      }
      awaitPartnerCountryRow(visible = false)
    }
  }

  test("open and close partner country settings") {
    stateMachine().test(props) {
      awaitPartnerCountryRow(visible = true).supportedRows
        .first { row -> row is SettingsListUiProps.SettingsListRow.PartnerCountry }.onClick()
      awaitBodyMock<PartnerCountryProps> { onBack() }
      awaitPartnerCountryRow(visible = true)
    }
  }

  test("App Key Wallet row reacts to live feature flag updates") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.none { it is SettingsListUiProps.SettingsListRow.AppKeyWallet }.shouldBe(true)
      }
      appKeyWalletFeatureFlag.setFlagValue(BooleanFlag(true))
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.any { it is SettingsListUiProps.SettingsListRow.AppKeyWallet }.shouldBe(true)
      }
    }
  }

  test("no Coin labels row in Settings while coin control is available") {
    coinControlFeatureFlag.setFlagValue(BooleanFlag(true))
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.map { it::class.simpleName }.shouldNotContain("CoinLabels")
      }
    }
  }

  test("Labels in UTXO management opens coin labels, and back returns to UTXO management") {
    coinControlFeatureFlag.setFlagValue(BooleanFlag(true))
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.UtxoManagement }
          .onClick()
      }
      awaitBodyMock<UtxoManagementUiProps> {
        onShowLabels()
      }
      awaitBodyMock<CoinLabelsUiProps> {
        onBack()
      }
      awaitBodyMock<UtxoManagementUiProps> {
        onBack()
      }
      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("UTXO management replaces consolidation while coin control is available") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.any { it is SettingsListUiProps.SettingsListRow.UtxoConsolidation }
          .shouldBe(true)
        supportedRows.none { it is SettingsListUiProps.SettingsListRow.UtxoManagement }
          .shouldBe(true)
      }
      coinControlFeatureFlag.setFlagValue(BooleanFlag(true))
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.none { it is SettingsListUiProps.SettingsListRow.UtxoConsolidation }
          .shouldBe(true)
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.UtxoManagement }
          .onClick()
      }
      awaitBodyMock<UtxoManagementUiProps> {
        account.shouldBe(FullAccountMock)
        onConsolidationSuccess()
        propsOnBackCalls.awaitItem()
        onBack()
      }
      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("settings list deeplink") {
    val props = props.copy(
      settingsListState = SettingsHomeUiStateMachineImpl.SettingsListState.ShowingInheritanceUiState(
        ManagingInheritanceTab.Beneficiaries
      )
    )
    stateMachine().test(props) {
      awaitBodyMock<InheritanceManagementUiProps> {
        onBack()
      }
      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("open and close mobile pay") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.MobilePay }.onClick()
      }
      awaitBodyMock<MobilePaySettingsUiProps> {
        onBack()
      }
      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("open and close notifications") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.NotificationPreferences }
          .onClick()
      }

      awaitBodyMock<NotificationPreferencesProps> {
        onBack()
      }

      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("open and close custom electrum server") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.CustomElectrumServer }
          .onClick()
      }
      awaitBodyMock<CustomElectrumServerProps> {
        onBack()
      }
      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("open and close currency preference") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.AppearancePreference }
          .onClick()
      }
      awaitBodyMock<AppearancePreferenceProps> {
        onBack.shouldNotBeNull().invoke()
      }
      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("open and close trusted contacts settings") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.TrustedContacts }.onClick()
      }

      awaitBody<NavigatorModelFake> {
        initialScreen.shouldBeTypeOf<TrustedContactManagementScreen>()
        onExit()
      }

      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("open and close help center") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.HelpCenter }.onClick()
      }
      awaitBodyMock<HelpCenterUiProps> {
        onBack()
      }
      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("open and close mobile devices") {
    stateMachine().test(props) {
      awaitBodyMock<SettingsListUiProps> {
        supportedRows.first { it is SettingsListUiProps.SettingsListRow.RotateAuthKey }.onClick()
      }
      awaitBodyMock<RotateAuthKeyUIStateMachineProps> {
        origin.shouldBeTypeOf<RotateAuthKeyUIOrigin.Settings>().onBack()
      }
      awaitBodyMock<SettingsListUiProps>()
    }
  }

  test("shows status bar from props") {
    stateMachine().test(props.copy(homeStatusBannerModel = StatusBannerModelMock)) {
      awaitItem().statusBannerModel.shouldNotBeNull()
    }
  }

  context("debug menu") {
    test("enabled in AppVariant.Team") {
      stateMachine(AppVariant.Team).test(props) {
        awaitBodyMock<SettingsListUiProps> {
          supportedRows.single { it is DebugMenu }
        }
      }
    }

    test("enabled in AppVariant.Development") {
      stateMachine(AppVariant.Development).test(props) {
        awaitBodyMock<SettingsListUiProps> {
          supportedRows.single { it is DebugMenu }
        }
      }
    }

    test("disabled in AppVariant.Customer") {
      stateMachine(AppVariant.Customer).test(props) {
        awaitBodyMock<SettingsListUiProps> {
          supportedRows.none { it is DebugMenu }
        }
      }
    }

    test("disabled in AppVariant.Emergency") {
      stateMachine(AppVariant.Emergency).test(props) {
        awaitBodyMock<SettingsListUiProps> {
          supportedRows.none { it is DebugMenu }
        }
      }
    }
  }
})

private suspend fun ReceiveTurbine<ScreenModel>.awaitPartnerCountryRow(
  visible: Boolean,
): SettingsListUiProps {
  val screen = awaitUntilScreenWithBody<BodyModelMock<*>>(
    matchingBody = { body ->
      val props = body.latestProps as? SettingsListUiProps
      props != null && props.supportedRows.any { row ->
        row is SettingsListUiProps.SettingsListRow.PartnerCountry
      } == visible
    }
  )
  return (screen.body as BodyModelMock<*>).latestProps as SettingsListUiProps
}
