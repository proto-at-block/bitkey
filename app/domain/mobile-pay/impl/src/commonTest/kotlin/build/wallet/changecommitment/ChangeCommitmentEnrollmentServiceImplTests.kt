package build.wallet.changecommitment

import build.wallet.account.AccountServiceFake
import build.wallet.bitkey.f8e.ChangeCommitment
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.PrivateAccountMock
import build.wallet.bitkey.keybox.withNewSpendingKeyset
import build.wallet.chaincode.delegation.ChangeCommitmentWindow
import build.wallet.coroutines.turbine.turbines
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.FeatureFlagValue.DoubleFlag
import build.wallet.feature.flags.*
import build.wallet.keybox.KeyboxDaoMock
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.get
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.datetime.Instant

class ChangeCommitmentEnrollmentServiceImplTests : FunSpec({
  val accountService = AccountServiceFake()
  val dao = KeyboxDaoMock(turbines::create)
  val registration = ChangeCommitmentRegistrationServiceFake()
  val flags = FeatureFlagDaoFake()
  val enabled = ChangeCommitmentEnrollmentFeatureFlag(flags)
  val count = ChangeCommitmentWindowSizeFeatureFlag(flags)
  val service = ChangeCommitmentEnrollmentServiceImpl(
    accountService = accountService,
    keyboxDao = dao,
    registrationService = registration,
    enrollmentFeatureFlag = enabled,
    windowSizeFeatureFlag = count
  )
  val account = PrivateAccountMock
  val original = account.keybox.activeSpendingKeyset
  val registered = original.copy(
    f8eSpendingKeyset = original.f8eSpendingKeyset.copy(
      changeCommitment = ChangeCommitment(
        root = "ab".repeat(32),
        rangeStart = 0,
        rangeEnd = 8,
        leafVersion = 1,
        registeredAt = Instant.parse("2026-10-06T00:00:00Z")
      )
    )
  )

  suspend fun enroll() =
    service.enroll(authorize = { error("Registration fake must not require hardware") })

  suspend fun requiresEnrollment() =
    service.requiresEnrollment(dao.activeKeybox.value.get() ?: account.keybox).first()

  beforeTest {
    accountService.reset()
    dao.reset()
    registration.reset()
    enabled.setFlagValue(BooleanFlag(true))
    count.setFlagValue(DoubleFlag(8.0))
    accountService.setActiveAccount(account)
    dao.activeKeybox.value = Ok(account.keybox)
    registration.refreshResult = Ok(original)
    registration.registerResult = Ok(registered)
  }

  test("default off touches neither account nor registration") {
    enabled.setFlagValue(BooleanFlag(false))
    accountService.reset()

    enroll() shouldBe Ok(Unit)

    registration.refreshRequests.size shouldBe 0
    registration.registerRequests.size shouldBe 0
    service.requiresEnrollment(account.keybox).first() shouldBe Ok(false)
  }

  test("legacy keysets retain their existing path") {
    accountService.setActiveAccount(FullAccountMock)

    enroll() shouldBe Ok(Unit)

    registration.refreshRequests.size shouldBe 0
  }

  test("missing metadata requires enrollment without any lifecycle journal") {
    service.requiresEnrollment(account.keybox).first() shouldBe Ok(true)
  }

  test("same keyset with commitment does not require enrollment") {
    service.requiresEnrollment(account.keybox.withNewSpendingKeyset(registered)).first() shouldBe
      Ok(false)
  }

  test("private keyset replacement requires enrollment even if previous keyset was enrolled") {
    val previous = account.keybox.withNewSpendingKeyset(registered)
    val replacement = previous.withNewSpendingKeyset(original.copy(localId = "replacement"))

    service.requiresEnrollment(previous).first() shouldBe Ok(false)
    service.requiresEnrollment(replacement).first() shouldBe Ok(true)
  }

  test("legacy metadata does not require enrollment") {
    service.requiresEnrollment(FullAccountMock.keybox).first() shouldBe Ok(false)
  }

  test("new private keyset enrolls once and stores the verified commitment") {
    enroll() shouldBe Ok(Unit)

    registration.registerRequests.single().window.rangeStart shouldBe 0L
    registration.registerRequests.single().window.rangeEnd shouldBe 8L
    dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe registered
    requiresEnrollment() shouldBe Ok(false)
  }

  test("same keyset restore rebuilds verified tree without new hardware registration") {
    registration.refreshResult = Ok(registered)

    enroll() shouldBe Ok(Unit)

    registration.registerRequests.size shouldBe 0
    dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe registered
  }

  test("superseded registration persists the verified authoritative root") {
    registration.registerResult = Err(ChangeCommitmentRegistrationError.Superseded(registered))

    enroll() shouldBe Ok(Unit)

    registration.registerRequests.size shouldBe 1
    dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe registered
  }

  test("superseded registration cannot update a replacement account") {
    registration.registerResult = Err(ChangeCommitmentRegistrationError.Superseded(registered))
    dao.activeKeybox.value = Ok(account.keybox.copy(localId = "replacement-keybox"))

    enroll() shouldBe Err(ChangeCommitmentEnrollmentError.AccountChanged)

    dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe original
  }

  listOf(0.0, 4.0).forEach { newCount ->
    test("lowered N $newCount preserves a restored full-size window without a tap") {
      count.setFlagValue(DoubleFlag(newCount))
      val full = registered.copy(
        f8eSpendingKeyset = registered.f8eSpendingKeyset.copy(
          changeCommitment = registered.f8eSpendingKeyset.changeCommitment!!.copy(
            rangeEnd = ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE
          )
        )
      )
      registration.refreshResult = Ok(full)

      enroll() shouldBe Ok(Unit)

      registration.registerRequests.size shouldBe 0
      dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe full
    }
  }

  test("changed N applies to the next registration within the fixed supported bound") {
    count.setFlagValue(DoubleFlag(ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE.toDouble()))

    enroll() shouldBe Ok(Unit)

    registration.registerRequests.single().window.rangeEnd shouldBe
      ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE
  }

  test("interrupted response resumes from authoritative metadata") {
    registration.registerResult = Err(ChangeCommitmentRegistrationError.AuthorizationExpired)

    enroll() shouldBe Err(ChangeCommitmentRegistrationError.AuthorizationExpired)
    requiresEnrollment() shouldBe Ok(true)

    registration.refreshResult = Ok(registered)

    enroll() shouldBe Ok(Unit)
    registration.registerRequests.size shouldBe 1
  }

  test("missing or mismatching tree leaves enrollment pending and metadata unchanged") {
    registration.refreshResult = Err(ChangeCommitmentRegistrationError.Mismatch)

    enroll() shouldBe Err(ChangeCommitmentRegistrationError.Mismatch)

    registration.registerRequests.size shouldBe 0
    dao.activeKeybox.value.get()!!.activeSpendingKeyset shouldBe original
    requiresEnrollment() shouldBe Ok(true)
  }

  test("account replacement during enrollment cannot resurrect previous keyset") {
    dao.activeKeybox.value = Ok(account.keybox.copy(localId = "replacement-keybox"))

    enroll() shouldBe Err(ChangeCommitmentEnrollmentError.AccountChanged)

    dao.activeKeybox.value.get()!!.localId shouldBe "replacement-keybox"
    requiresEnrollment() shouldBe Ok(true)
  }

  test("onboarding keyset can persist metadata before activation") {
    accountService.saveAccountAndBeginOnboarding(account)
    dao.activeKeybox.value = Ok(null)
    dao.onboardingKeybox.value = Ok(account.keybox)

    enroll() shouldBe Ok(Unit)

    dao.onboardingKeybox.value.get()!!.activeSpendingKeyset shouldBe registered
  }

  test("missing commitment in registration response is rejected") {
    registration.registerResult = Ok(original)

    enroll() shouldBe Err(ChangeCommitmentRegistrationError.Mismatch)

    requiresEnrollment() shouldBe Ok(true)
  }

  listOf(
    0.0,
    -1.0,
    1.5,
    Double.NaN,
    Double.POSITIVE_INFINITY,
    ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE + 1.0
  ).forEach { invalid ->
    test("invalid configured window $invalid never registers") {
      count.setFlagValue(DoubleFlag(invalid))

      enroll() shouldBe Err(ChangeCommitmentEnrollmentError.ConfigurationUnavailable)

      registration.refreshRequests.size shouldBe 1
      registration.registerRequests.size shouldBe 0
    }
  }
})
