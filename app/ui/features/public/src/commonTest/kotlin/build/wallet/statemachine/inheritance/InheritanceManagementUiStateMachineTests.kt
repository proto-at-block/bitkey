package build.wallet.statemachine.inheritance

import build.wallet.bitkey.inheritance.BenefactorLockedClaimFake
import build.wallet.bitkey.inheritance.BeneficiaryLockedClaimBothDescriptorsFake
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.relationships.BeneficiaryInvitationFake
import build.wallet.bitkey.relationships.EndorsedTrustedContactFake1
import build.wallet.bitkey.relationships.ProtectedCustomerFake
import build.wallet.bitkey.relationships.TrustedContactAlias
import build.wallet.bitkey.relationships.TrustedContactAuthenticationState.FAILED
import build.wallet.bitkey.relationships.TrustedContactAuthenticationState.TAMPERED
import build.wallet.bitkey.relationships.UnendorsedBeneficiaryFake
import build.wallet.coroutines.turbine.turbines
import build.wallet.inheritance.ContactClaimState
import build.wallet.inheritance.InheritanceServiceMock
import build.wallet.platform.web.InAppBrowserNavigatorMock
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.StateMachineMock
import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.inheritance.claims.complete.CompleteInheritanceClaimUiStateMachine
import build.wallet.statemachine.inheritance.claims.complete.CompleteInheritanceClaimUiStateMachineProps
import build.wallet.statemachine.inheritance.claims.start.StartClaimUiStateMachine
import build.wallet.statemachine.inheritance.claims.start.StartClaimUiStateMachineProps
import build.wallet.statemachine.moneyhome.card.CardModel
import build.wallet.statemachine.moneyhome.card.inheritance.InheritanceCardUiProps
import build.wallet.statemachine.moneyhome.card.inheritance.InheritanceCardUiStateMachine
import build.wallet.statemachine.send.SendUiProps
import build.wallet.statemachine.send.SendUiStateMachine
import build.wallet.statemachine.trustedcontact.TrustedContactEnrollmentUiProps
import build.wallet.statemachine.trustedcontact.TrustedContactEnrollmentUiStateMachine
import build.wallet.statemachine.trustedcontact.reinvite.ReinviteTrustedContactUiProps
import build.wallet.statemachine.trustedcontact.reinvite.ReinviteTrustedContactUiStateMachine
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitSheet
import build.wallet.ui.model.list.ListItemAccessory
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant

class InheritanceManagementUiStateMachineTests : FunSpec({

  val inheritanceService = InheritanceServiceMock(turbines.create("sync-calls"))

  val stateMachine = InheritanceManagementUiStateMachineImpl(
    inviteBeneficiaryUiStateMachine = object : InviteBeneficiaryUiStateMachine,
      ScreenStateMachineMock<InviteBeneficiaryUiProps>(id = "invite-beneficiary") {},
    trustedContactEnrollmentUiStateMachine = object : TrustedContactEnrollmentUiStateMachine,
      ScreenStateMachineMock<TrustedContactEnrollmentUiProps>(id = "trusted-contact-enrollment") {},
    cancelingClaimUiStateMachine = object : CancelingClaimUiStateMachine,
      ScreenStateMachineMock<CancelingClaimUiProps>(id = "canceling-claim") {},
    removingRelationshipUiStateMachine = object : RemovingRelationshipUiStateMachine,
      ScreenStateMachineMock<RemovingRelationshipUiProps>(id = "removing-relationship") {},
    inheritanceService = inheritanceService,
    startClaimUiStateMachine = object : StartClaimUiStateMachine,
      ScreenStateMachineMock<StartClaimUiStateMachineProps>(id = "start-claim") {},
    completeClaimUiStateMachine = object : CompleteInheritanceClaimUiStateMachine,
      ScreenStateMachineMock<CompleteInheritanceClaimUiStateMachineProps>(id = "complete-claim") {},
    reinviteTrustedContactUiStateMachine = object : ReinviteTrustedContactUiStateMachine,
      ScreenStateMachineMock<ReinviteTrustedContactUiProps>(id = "reinvite") {},
    declineInheritanceClaimUiStateMachine = object : DeclineInheritanceClaimUiStateMachine,
      ScreenStateMachineMock<DeclineInheritanceClaimUiProps>(id = "decline-claim") {},
    inAppBrowserNavigator = InAppBrowserNavigatorMock(turbines::create),
    inheritanceCardUiStateMachine = object : InheritanceCardUiStateMachine,
      StateMachineMock<InheritanceCardUiProps, List<CardModel>>(
        initialModel = emptyList()
      ) {},
    sendUiStateMachine = object : SendUiStateMachine,
      ScreenStateMachineMock<SendUiProps>("send") {},
    clock = Clock.System,
  )

  val props = InheritanceManagementUiProps(
    account = FullAccountMock,
    selectedTab = ManagingInheritanceTab.Inheritance,
    onBack = {},
    onGoToUtxoConsolidation = {}
  )

  beforeTest {
    inheritanceService.reset()
  }

  test("removing a benefactor w/ an approved claim") {
    inheritanceService.benefactorClaimState.value = inheritanceService.benefactorClaimState.value
      .toMutableList()
      .apply {
        add(
          ContactClaimState.Benefactor(
            timestamp = Instant.DISTANT_PAST,
            relationship = ProtectedCustomerFake,
            claims = listOf(BeneficiaryLockedClaimBothDescriptorsFake)
          )
        )
      }
      .toImmutableList()

    stateMachine.test(props) {
      // Loading claims
      awaitBody<ManagingInheritanceBodyModel> {
        benefactors.items.size.shouldBe(0)
      }

      // claims loaded
      awaitBody<ManagingInheritanceBodyModel> {
        benefactors.items.size.shouldBe(1)

        benefactors.items[0].trailingAccessory
          .shouldBeTypeOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }

      awaitSheet<ManageInheritanceContactBodyModel> {
        onRemove()
      }

      awaitSheet<BeneficiaryApprovedClaimWarningBodyModel> {
        onTransferFunds()
      }

      awaitBodyMock<CompleteInheritanceClaimUiStateMachineProps>("complete-claim")
    }
  }

  test("expired beneficiary invitations display as expired") {
    inheritanceService.beneficiaryClaimState.value = inheritanceService.beneficiaryClaimState.value
      .toMutableList()
      .apply {
        add(
          ContactClaimState.Beneficiary(
            timestamp = Instant.DISTANT_PAST,
            relationship = BeneficiaryInvitationFake.copy(expiresAt = Instant.DISTANT_PAST),
            claims = emptyList(),
            isInvite = true
          )
        )
      }
      .toImmutableList()

    stateMachine.test(props.copy(selectedTab = ManagingInheritanceTab.Beneficiaries)) {
      // Loading claims
      awaitBody<ManagingInheritanceBodyModel> {
        beneficiaries.items.size.shouldBe(0)
      }

      // claims loaded
      awaitBody<ManagingInheritanceBodyModel> {
        beneficiaries.items.size.shouldBe(1)
        beneficiaries.items[0].secondaryText.shouldBe("Expired")
        hasPendingBeneficiaries.shouldBe(false)
      }
    }
  }

  test("removing a beneficiary w/ an approved claim") {
    inheritanceService.beneficiaryClaimState.value = inheritanceService.beneficiaryClaimState.value
      .toMutableList()
      .apply {
        add(
          ContactClaimState.Beneficiary(
            timestamp = Instant.DISTANT_PAST,
            relationship = EndorsedTrustedContactFake1,
            claims = listOf(BenefactorLockedClaimFake),
            isInvite = false
          )
        )
      }
      .toImmutableList()

    stateMachine.test(props) {
      // Loading claims
      awaitBody<ManagingInheritanceBodyModel> {
        beneficiaries.items.size.shouldBe(0)
      }

      // claims loaded
      awaitBody<ManagingInheritanceBodyModel> {
        beneficiaries.items.size.shouldBe(1)

        beneficiaries.items[0].trailingAccessory
          .shouldBeTypeOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }

      awaitSheet<ManageInheritanceContactBodyModel> {
        onRemove()
      }

      awaitSheet<BenefactorApprovedClaimWarningBodyModel> {
        onTransferFunds()
      }

      awaitBodyMock<SendUiProps>("send")
    }
  }

  test("unendorsed beneficiaries display their setup status") {
    inheritanceService.beneficiaryClaimState.value = listOf(
      UnendorsedBeneficiaryFake.copy(trustedContactAlias = TrustedContactAlias("pending")),
      UnendorsedBeneficiaryFake.copy(
        trustedContactAlias = TrustedContactAlias("failed"),
        authenticationState = FAILED
      ),
      UnendorsedBeneficiaryFake.copy(
        trustedContactAlias = TrustedContactAlias("invalid"),
        authenticationState = TAMPERED
      )
    ).map {
      ContactClaimState.Beneficiary(
        timestamp = Instant.DISTANT_PAST,
        relationship = it,
        claims = emptyList(),
        isInvite = false
      )
    }.toImmutableList()

    stateMachine.test(props.copy(selectedTab = ManagingInheritanceTab.Beneficiaries)) {
      // Loading claims
      awaitBody<ManagingInheritanceBodyModel> {
        beneficiaries.items.size.shouldBe(0)
      }

      // claims loaded
      awaitBody<ManagingInheritanceBodyModel> {
        beneficiaries.items.map { it.secondaryText }
          .shouldContainExactly("Pending", "Failed", "Invalid")
        hasPendingBeneficiaries.shouldBe(false)
      }
    }
  }

  test("removing a failed unendorsed beneficiary") {
    val failedBeneficiary = UnendorsedBeneficiaryFake.copy(authenticationState = FAILED)
    inheritanceService.beneficiaryClaimState.value = listOf(
      ContactClaimState.Beneficiary(
        timestamp = Instant.DISTANT_PAST,
        relationship = failedBeneficiary,
        claims = emptyList(),
        isInvite = false
      )
    ).toImmutableList()

    stateMachine.test(props.copy(selectedTab = ManagingInheritanceTab.Beneficiaries)) {
      // Loading claims
      awaitBody<ManagingInheritanceBodyModel> {
        beneficiaries.items.size.shouldBe(0)
      }

      // claims loaded
      awaitBody<ManagingInheritanceBodyModel> {
        beneficiaries.items.single().trailingAccessory
          .shouldBeTypeOf<ListItemAccessory.ButtonAccessory>()
          .model
          .onClick()
      }

      awaitSheet<ManageInheritanceContactBodyModel> {
        header.shouldNotBeNull().sublineModel.shouldBeTypeOf<LabelModel.StringModel>().string
          .shouldBe("Setup for this beneficiary didn't complete. Remove them and send a new invite to try again.")
        claimControls.shouldBe(ManageInheritanceContactBodyModel.ClaimControls.None)
        onRemove()
      }

      awaitBodyMock<RemovingRelationshipUiProps>("removing-relationship") {
        recoveryEntity.shouldBe(failedBeneficiary)
        hasActiveClaim.shouldBe(false)
      }
    }
  }
})
