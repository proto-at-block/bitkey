package build.wallet.statemachine.home.full

import bitkey.ui.framework.NavigatorModelFake
import bitkey.ui.framework.NavigatorPresenterFake
import bitkey.ui.screens.securityhub.SecurityHubScreen
import build.wallet.analytics.events.screen.id.PartnershipsEventTrackerScreenId
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.SoftwareAccountMock
import build.wallet.coroutines.createBackgroundScope
import build.wallet.coroutines.turbine.turbines
import build.wallet.money.currency.USD
import build.wallet.navigation.v1.NavigationScreenId
import build.wallet.partnerships.*
import build.wallet.platform.links.AppRestrictions
import build.wallet.platform.links.DeepLinkHandler
import build.wallet.platform.links.OpenDeeplinkResult
import build.wallet.platform.web.InAppBrowserNavigatorMock
import build.wallet.router.Route
import build.wallet.router.Router
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.StateMachineMock
import build.wallet.statemachine.cloud.health.RepairAppKeyBackupProps
import build.wallet.statemachine.cloud.health.RepairCloudBackupStateMachine
import build.wallet.statemachine.core.test
import build.wallet.statemachine.inheritance.InheritanceClaimNotificationUiProps
import build.wallet.statemachine.inheritance.InheritanceClaimNotificationUiStateMachine
import build.wallet.statemachine.limit.SetSpendingLimitUiStateMachine
import build.wallet.statemachine.limit.SpendingLimitProps
import build.wallet.statemachine.moneyhome.full.MoneyHomeUiProps
import build.wallet.statemachine.moneyhome.full.MoneyHomeUiStateMachine
import build.wallet.statemachine.nfc.DescriptorRepairUiProps
import build.wallet.statemachine.nfc.DescriptorRepairUiStateMachine
import build.wallet.statemachine.partnerships.expected.ExpectedTransactionNoticeProps
import build.wallet.statemachine.partnerships.expected.ExpectedTransactionNoticeUiStateMachine
import build.wallet.statemachine.partnerships.transferlink.PartnerTransferLinkRequiresFullAccountBodyModel
import build.wallet.statemachine.settings.full.SettingsHomeUiProps
import build.wallet.statemachine.settings.full.SettingsHomeUiStateMachine
import build.wallet.statemachine.status.HomeStatusBannerUiProps
import build.wallet.statemachine.status.HomeStatusBannerUiStateMachine
import build.wallet.statemachine.trustedcontact.RecoveryRelationshipNotificationUiProps
import build.wallet.statemachine.trustedcontact.RecoveryRelationshipNotificationUiStateMachine
import build.wallet.statemachine.trustedcontact.TrustedContactEnrollmentUiProps
import build.wallet.statemachine.trustedcontact.TrustedContactEnrollmentUiStateMachine
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.time.ClockFake
import build.wallet.time.TimeZoneProviderMock
import build.wallet.ui.model.status.StatusBannerModel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.datetime.Instant

class HomeUiStateMachineImplTests : FunSpec({
  val expectedTransactionNoticeUiStateMachine = object : ExpectedTransactionNoticeUiStateMachine,
    ScreenStateMachineMock<ExpectedTransactionNoticeProps>(
      "expected-transaction-notice"
    ) {}

  val deepLinkCalls = turbines.create<String>("Deep Links")
  val deepLinkHandler = object : DeepLinkHandler {
    override fun openDeeplink(
      url: String,
      appRestrictions: AppRestrictions?,
    ): OpenDeeplinkResult {
      deepLinkCalls.add(url)

      return OpenDeeplinkResult.Opened(OpenDeeplinkResult.AppRestrictionResult.Success)
    }
  }

  val inAppBrowserNavigator = InAppBrowserNavigatorMock(turbines::create)
  val partnershipsTransactionsService = PartnershipTransactionsServiceMock(
    clearCalls = turbines.create("clear calls"),
    syncCalls = turbines.create("sync calls"),
    createCalls = turbines.create("create calls"),
    fetchMostRecentCalls = turbines.create("fetch most recent calls"),
    updateRecentTransactionStatusCalls = turbines.create("update recent transaction status calls"),
    getCalls = turbines.create("get transaction by id calls")
  )
  fun stateMachine(appCoroutineScope: CoroutineScope) =
    HomeUiStateMachineImpl(
      homeStatusBannerUiStateMachine =
        object : HomeStatusBannerUiStateMachine,
          StateMachineMock<HomeStatusBannerUiProps, StatusBannerModel?>(
            initialModel = null
          ) {},
      moneyHomeUiStateMachine =
        object : MoneyHomeUiStateMachine, ScreenStateMachineMock<MoneyHomeUiProps>(
          "money-home"
        ) {},
      settingsHomeUiStateMachine =
        object : SettingsHomeUiStateMachine, ScreenStateMachineMock<SettingsHomeUiProps>(
          "settings"
        ) {},
      setSpendingLimitUiStateMachine =
        object : SetSpendingLimitUiStateMachine, ScreenStateMachineMock<SpendingLimitProps>(
          "set-spending-limit"
        ) {},
      trustedContactEnrollmentUiStateMachine =
        object : TrustedContactEnrollmentUiStateMachine,
          ScreenStateMachineMock<TrustedContactEnrollmentUiProps>(
            "trusted-contact-enrollment"
          ) {},
      expectedTransactionNoticeUiStateMachine = expectedTransactionNoticeUiStateMachine,
      deepLinkHandler = deepLinkHandler,
      inAppBrowserNavigator = inAppBrowserNavigator,
      clock = ClockFake(),
      timeZoneProvider = TimeZoneProviderMock(),
      partnershipTransactionsService = partnershipsTransactionsService,
      inheritanceClaimNotificationUiStateMachine = object :
        InheritanceClaimNotificationUiStateMachine,
        ScreenStateMachineMock<InheritanceClaimNotificationUiProps>(
          "inheritance-claim-notifications"
        ) {},
      recoveryRelationshipNotificationUiStateMachine = object :
        RecoveryRelationshipNotificationUiStateMachine,
        ScreenStateMachineMock<RecoveryRelationshipNotificationUiProps>(
          "recovery-relationship-notifications"
        ) {},
      appCoroutineScope = appCoroutineScope,
      navigatorPresenter = NavigatorPresenterFake(),
      repairCloudBackupStateMachine = object : RepairCloudBackupStateMachine,
        ScreenStateMachineMock<RepairAppKeyBackupProps>(
          "repair-cloud-backup"
        ) {},
      descriptorRepairUiStateMachine = object : DescriptorRepairUiStateMachine,
        ScreenStateMachineMock<DescriptorRepairUiProps>(
          "descriptor-repair"
        ) {}
    )

  val props =
    HomeUiProps(
      account = FullAccountMock
    )

  val softwareAccountProps = HomeUiProps(account = SoftwareAccountMock)

  beforeEach {
    Router.reset()
    partnershipsTransactionsService.reset()
  }

  test("partner transfer link shows full account required for software account") {
    stateMachine(createBackgroundScope()).test(softwareAccountProps) {
      awaitBodyMock<MoneyHomeUiProps>()

      Router.route = Route.PartnerTransferLinkDeeplink(
        partner = "MoonPay",
        event = "transaction_created",
        eventId = "id"
      )

      inAppBrowserNavigator.onCloseCalls.awaitItem()

      awaitBody<PartnerTransferLinkRequiresFullAccountBodyModel>(
        PartnershipsEventTrackerScreenId.PARTNER_TRANSFER_LINK_REQUIRES_FULL_ACCOUNT
      ) {
        onDismiss()
      }

      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBe(MoneyHomeUiProps.Origin.Launch)
      }
      Router.route.shouldBe(null)
    }
  }

  test("initial screen is money home") {
    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps>()
    }
  }

  test("switch to settings tab and back returns to money home settings origin") {
    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps> {
        onSettings()
      }

      awaitBodyMock<SettingsHomeUiProps> {
        onBack()
      }

      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBe(MoneyHomeUiProps.Origin.Settings)
      }
    }
  }

  test("switch to settings from partner transfer link and back returns to money home settings origin") {
    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps>()

      Router.route =
        Route.from("https://bitkey.world/links/app?context=partner_transfer_link&event=transaction_created&source=MoonPay&event_id=transfer-link-id")

      inAppBrowserNavigator.onCloseCalls.awaitItem()

      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBeTypeOf<MoneyHomeUiProps.Origin.PartnershipTransferLink>().run {
          request.partner.shouldBe("MoonPay")
          request.event.shouldBe("transaction_created")
          request.eventId.shouldBe("transfer-link-id")
        }
        onSettings()
      }

      awaitBodyMock<SettingsHomeUiProps> {
        onBack()
      }

      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBe(MoneyHomeUiProps.Origin.Settings)
      }
    }
  }

  test("switch to settings from security hub and back returns to security hub") {
    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps> {
        onGoToSecurityHub()
      }

      awaitBody<NavigatorModelFake> {
        initialScreen.shouldBeTypeOf<SecurityHubScreen>()
      }

      Router.route = Route.NavigationDeeplink(screen = NavigationScreenId.NAVIGATION_SCREEN_ID_SETTINGS)

      awaitBodyMock<SettingsHomeUiProps> {
        onBack()
      }

      awaitBody<NavigatorModelFake> {
        initialScreen.shouldBeTypeOf<SecurityHubScreen>()
      }
    }
  }

  test("cloud backup health does not sync when app is inactive") {
    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps>()
    }
  }

  test("W3 upgrade completion routes to money home with W3 upgrade complete origin") {
    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBe(MoneyHomeUiProps.Origin.Launch)
      }

      Router.route = Route.W3UpgradeComplete

      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBe(MoneyHomeUiProps.Origin.W3UpgradeComplete)
      }
    }
  }

  test("partner sell app link invokes") {
    partnershipsTransactionsService.transactions.value = listOf(
      PartnershipTransaction(
        id = PartnershipTransactionId("01J91MGSEQ5JA0Q456ZQBN61D4"),
        status = PartnershipTransactionStatus.PENDING,
        type = PartnershipTransactionType.SALE,
        context = null,
        partnerInfo = PartnerInfoFake,
        cryptoAmount = .1,
        txid = "txid",
        fiatAmount = 1000.0,
        fiatCurrency = USD.textCode,
        paymentMethod = null,
        created = Instant.DISTANT_PAST,
        updated = Instant.DISTANT_PAST,
        sellWalletAddress = null,
        partnerTransactionUrl = null
      )
    )

    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBe(MoneyHomeUiProps.Origin.Launch)
      }

      Router.route =
        Route.from("https://bitkey.world/links/app?context=partner_sale&event=transaction_created&source=MoonPay&event_id=01J91MGSEQ5JA0Q456ZQBN61D4")

      partnershipsTransactionsService.getCalls.awaitItem()
        .shouldBe(PartnershipTransactionId("01J91MGSEQ5JA0Q456ZQBN61D4"))

      awaitBodyMock<MoneyHomeUiProps> {
        inAppBrowserNavigator.onCloseCalls.awaitItem()

        origin.shouldBe(
          MoneyHomeUiProps.Origin.PartnershipsSell(
            partnerId = PartnerId("MoonPay"),
            event = PartnershipEvent("transaction_created"),
            partnerTransactionId = PartnershipTransactionId("01J91MGSEQ5JA0Q456ZQBN61D4")
          )
        )
      }
    }
  }

  test("partner sell app link does not invoke when transaction is not found") {
    partnershipsTransactionsService.transactions.value = listOf(
      PartnershipTransaction(
        id = PartnershipTransactionId("db-id"),
        status = PartnershipTransactionStatus.PENDING,
        type = PartnershipTransactionType.SALE,
        context = null,
        partnerInfo = PartnerInfoFake,
        cryptoAmount = .1,
        txid = "txid",
        fiatAmount = 1000.0,
        fiatCurrency = USD.textCode,
        paymentMethod = null,
        created = Instant.DISTANT_PAST,
        updated = Instant.DISTANT_PAST,
        sellWalletAddress = null,
        partnerTransactionUrl = null
      )
    )

    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBe(MoneyHomeUiProps.Origin.Launch)
      }

      Router.route =
        Route.from("https://bitkey.world/links/app?context=partner_sale&event=transaction_created&source=MoonPay&event_id=not-found-id")

      inAppBrowserNavigator.onCloseCalls.awaitItem()
      partnershipsTransactionsService.getCalls.awaitItem()
        .shouldBe(PartnershipTransactionId("not-found-id"))
    }
  }

  test("deep link routing for beneficiary invite") {
    Router.route = Route.BeneficiaryInvite("inviteCode")

    stateMachine(createBackgroundScope()).test(props) {
      awaitBodyMock<MoneyHomeUiProps> {
        origin.shouldBe(MoneyHomeUiProps.Origin.Launch)
      }

      awaitBodyMock<TrustedContactEnrollmentUiProps>("trusted-contact-enrollment") {
        inviteCode.shouldBe("inviteCode")
      }
    }
  }
})
