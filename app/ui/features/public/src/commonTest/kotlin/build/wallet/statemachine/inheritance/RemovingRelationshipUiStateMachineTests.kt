package build.wallet.statemachine.inheritance

import build.wallet.bitkey.inheritance.BeneficiaryPendingClaimFake
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.relationships.EndorsedTrustedContactFake1
import build.wallet.bitkey.relationships.ProtectedCustomerFake
import build.wallet.compose.collections.emptyImmutableList
import build.wallet.compose.collections.immutableListOf
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.auth.HwFactorProofOfPossession
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.inheritance.InheritanceServiceMock
import build.wallet.relationships.RelationshipsServiceMock
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.auth.HardwareAuthUiProps
import build.wallet.statemachine.auth.HardwareAuthUiStateMachine
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.awaitSheet
import build.wallet.time.ClockFake
import build.wallet.ui.model.StandardClick
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class RemovingRelationshipUiStateMachineTests : FunSpec({
  val clock = ClockFake()
  val inheritanceService = InheritanceServiceMock(
    syncCalls = turbines.create("Sync Calls"),
    cancelClaimCalls = turbines.create("Cancel Claim Calls")
  )
  val relationshipsService = RelationshipsServiceMock(turbines::create, clock)
  val stateMachine = RemovingRelationshipUiStateMachineImpl(
    inheritanceService = inheritanceService,
    relationshipsService = relationshipsService,
    hardwareAuthUiStateMachine =
      object : HardwareAuthUiStateMachine, ScreenStateMachineMock<HardwareAuthUiProps>(
        id = "hardware-auth"
      ) {}
  )
  val onExitCalls = turbines.create<Unit>("Exit Remove Relationship State Machine")
  val onSuccessCalls = turbines.create<Unit>("Success Remove Relationship State Machine")
  val props = RemovingRelationshipUiProps(
    account = FullAccountMock,
    recoveryEntity = EndorsedTrustedContactFake1,
    hasActiveClaim = false,
    onExit = { onExitCalls.add(Unit) },
    onSuccess = { onSuccessCalls.add(Unit) },
    body = ManagingInheritanceBodyModel(
      onBack = {},
      onLearnMore = {},
      onInviteClick = StandardClick {},
      onTabRowClick = {},
      onAcceptInvitation = {},
      selectedTab = ManagingInheritanceTab.Inheritance,
      hasPendingBeneficiaries = false,
      beneficiaries = BeneficiaryListModel(
        beneficiaries = immutableListOf(),
        clock = clock,
        onManageClick = {}
      ),
      benefactors = BenefactorListModel(
        benefactors = emptyImmutableList(),
        onManageClick = {}
      )
    )
  )

  beforeTest {
    inheritanceService.startClaimResult = Ok(BeneficiaryPendingClaimFake)
  }

  test("Successful Deletion") {
    stateMachine.test(props) {
      awaitSheet<DestructiveInheritanceActionBodyModel> {
        isLoading.shouldBeFalse()
        onPrimaryClick()
      }

      awaitBodyMock<HardwareAuthUiProps> {
        onSuccess(PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession("fake")))
      }

      awaitSheet<DestructiveInheritanceActionBodyModel> {
        this.isLoading.shouldBeTrue()
      }

      inheritanceService.cancelClaimCalls?.awaitItem()
      relationshipsService.removeRelationshipCalls.awaitItem()
      onSuccessCalls.awaitItem()
    }
  }

  test("Failed Claim") {
    inheritanceService.cancelClaimResult = Err(Error("Failed to cancel claim"))

    stateMachine.test(props) {
      awaitSheet<DestructiveInheritanceActionBodyModel> {
        isLoading.shouldBeFalse()
        onPrimaryClick()
      }

      awaitBodyMock<HardwareAuthUiProps> {
        onSuccess(PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession("fake")))
      }

      awaitSheet<DestructiveInheritanceActionBodyModel> {
        this.isLoading.shouldBeTrue()
      }

      inheritanceService.cancelClaimCalls?.awaitItem()
      awaitBody<FormBodyModel> {
        primaryButton.shouldNotBeNull().apply {
          text.shouldContain("Okay")
          onClick()
        }
      }

      onExitCalls.awaitItem()
    }
  }

  test("Exit from initial screen") {
    stateMachine.test(props) {
      awaitSheet<DestructiveInheritanceActionBodyModel> {
        onClose()
      }
      onExitCalls.awaitItem()
    }
  }

  test("confirmation does not mention claims when there are no active claims") {
    stateMachine.test(props) {
      awaitSheet<DestructiveInheritanceActionBodyModel> {
        subline.shouldBe("This action cannot be undone.")
      }
    }
  }

  test("confirmation mentions the beneficiary's active claim") {
    stateMachine.test(props.copy(hasActiveClaim = true)) {
      awaitSheet<DestructiveInheritanceActionBodyModel> {
        subline.shouldBe(
          "This will cancel their active inheritance claim. This action cannot be undone."
        )
      }
    }
  }

  test("confirmation mentions the user's own active claim when removing a benefactor") {
    stateMachine.test(props.copy(recoveryEntity = ProtectedCustomerFake, hasActiveClaim = true)) {
      awaitSheet<DestructiveInheritanceActionBodyModel> {
        subline.shouldBe(
          "This will cancel your active inheritance claim. This action cannot be undone."
        )
      }
    }
  }
})
