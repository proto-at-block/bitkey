package build.wallet.statemachine.limit

import app.cash.turbine.plusAssign
import build.wallet.bitkey.keybox.FullAccountMock
import build.wallet.bitkey.keybox.PrivateAccountMock
import build.wallet.changecommitment.ChangeCommitmentEnrollmentError
import build.wallet.coroutines.turbine.turbines
import build.wallet.f8e.auth.HwFactorProofOfPossession
import build.wallet.f8e.auth.PrivilegedActionProof
import build.wallet.feature.FeatureFlagDaoFake
import build.wallet.feature.FeatureFlagValue.BooleanFlag
import build.wallet.feature.flags.ChangeCommitmentEnrollmentFeatureFlag
import build.wallet.limit.MobilePayEnabledDataMock
import build.wallet.limit.MobilePayServiceMock
import build.wallet.limit.SpendingLimit
import build.wallet.limit.SpendingLimitMock
import build.wallet.money.BitcoinMoney
import build.wallet.money.FiatMoney
import build.wallet.money.currency.USD
import build.wallet.money.display.FiatCurrencyPreferenceRepositoryMock
import build.wallet.money.formatter.MoneyDisplayFormatterFake
import build.wallet.platform.settings.Locale
import build.wallet.statemachine.ScreenStateMachineMock
import build.wallet.statemachine.changecommitment.ChangeCommitmentEnrollmentUiProps
import build.wallet.statemachine.changecommitment.ChangeCommitmentEnrollmentUiStateMachine
import build.wallet.statemachine.core.LoadingSuccessBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.test
import build.wallet.statemachine.limit.picker.SpendingLimitPickerUiProps
import build.wallet.statemachine.limit.picker.SpendingLimitPickerUiStateMachine
import build.wallet.statemachine.ui.awaitBody
import build.wallet.statemachine.ui.awaitBodyMock
import build.wallet.statemachine.ui.clickPrimaryButton
import build.wallet.time.TimeZoneProviderMock
import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.TimeZone

class SetSpendingLimitUiStateMachineImplTests : FunSpec({
  val onCloseCalls = turbines.create<Unit>("close calls")
  val onSetLimitCalls = turbines.create<SpendingLimit>("set limit calls")
  val mobilePayService = MobilePayServiceMock(turbines::create)

  val enrollmentFlag = ChangeCommitmentEnrollmentFeatureFlag(FeatureFlagDaoFake())
  val timeZoneProvider = TimeZoneProviderMock()
  val fiatCurrencyPreferenceRepository = FiatCurrencyPreferenceRepositoryMock(turbines::create)

  val stateMachine: SetSpendingLimitUiStateMachine =
    SetSpendingLimitUiStateMachineImpl(
      changeCommitmentEnrollmentFeatureFlag = enrollmentFlag,
      changeCommitmentEnrollmentUiStateMachine =
        object : ChangeCommitmentEnrollmentUiStateMachine,
          ScreenStateMachineMock<ChangeCommitmentEnrollmentUiProps>(
            id = "change-commitment-enrollment"
          ) {},
      spendingLimitPickerUiStateMachine =
        object : SpendingLimitPickerUiStateMachine,
          ScreenStateMachineMock<SpendingLimitPickerUiProps>(
            id = "spending-limit-picker"
          ) {},
      timeZoneProvider = timeZoneProvider,
      moneyDisplayFormatter = MoneyDisplayFormatterFake,
      fiatCurrencyPreferenceRepository = fiatCurrencyPreferenceRepository,
      mobilePayService = mobilePayService
    )

  val props = SpendingLimitProps(
    currentSpendingLimit = null,
    onClose = { onCloseCalls += Unit },
    onSetLimit = { onSetLimitCalls += it },
    account = FullAccountMock
  )

  beforeTest {
    enrollmentFlag.setFlagValue(BooleanFlag(false))
    mobilePayService.reset()
  }

  test("private Mobile Pay enrollment precedes limit authorization and preserves existing limit") {
    enrollmentFlag.setFlagValue(BooleanFlag(true))
    stateMachine.test(
      props.copy(account = PrivateAccountMock, currentSpendingLimit = SpendingLimitMock.amount)
    ) {
      awaitBodyMock<ChangeCommitmentEnrollmentUiProps> { onComplete() }
      awaitBodyMock<SpendingLimitPickerUiProps> { initialLimit shouldBe SpendingLimitMock.amount }
    }
  }

  test("canceling enrollment exits without submitting a spending limit") {
    enrollmentFlag.setFlagValue(BooleanFlag(true))
    stateMachine.test(props.copy(account = PrivateAccountMock)) {
      awaitBodyMock<ChangeCommitmentEnrollmentUiProps> { onCancel() }
      onCloseCalls.awaitItem()
    }
  }

  test("enrollment required while saving routes to enrollment and back to the picker") {
    mobilePayService.setLimitResult = Err(ChangeCommitmentEnrollmentError.EnrollmentRequired)

    stateMachine.test(props.copy(account = PrivateAccountMock)) {
      awaitBodyMock<SpendingLimitPickerUiProps> {
        onSaveLimit(
          FiatMoney.usd(100.0),
          BitcoinMoney.btc(1.0),
          PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession("")),
          Locale("en-US")
        )
      }
      awaitBody<LoadingSuccessBodyModel>()
      mobilePayService.setLimitCalls.awaitItem()

      mobilePayService.setLimitResult = Ok(Unit)
      awaitBodyMock<ChangeCommitmentEnrollmentUiProps> { onComplete() }
      awaitBodyMock<SpendingLimitPickerUiProps>()
    }
  }

  test("initial state with no spending limit") {
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock

    stateMachine.test(props) {
      awaitBodyMock<SpendingLimitPickerUiProps> {
        initialLimit.shouldBe(FiatMoney.zero(USD))
      }
    }
  }

  test("initial state with spending limit") {
    mobilePayService.mobilePayData.value = MobilePayEnabledDataMock

    val testProps = props.copy(
      currentSpendingLimit = SpendingLimitMock.amount
    )

    stateMachine.test(testProps) {
      awaitBodyMock<SpendingLimitPickerUiProps> {
        initialLimit.shouldBe(SpendingLimitMock.amount)
      }
    }
  }

  test("onSaveLimit leads to saving limit loading screen") {
    val limit = SpendingLimit(active = true, FiatMoney.usd(100.0), TimeZone.UTC)

    stateMachine.test(props) {
      awaitBodyMock<SpendingLimitPickerUiProps> {
        onSaveLimit(
          FiatMoney.usd(100.0),
          BitcoinMoney.btc(1.0),
          PrivilegedActionProof.HwKeyProof(HwFactorProofOfPossession("")),
          Locale("en-US")
        )
      }
      awaitBody<LoadingSuccessBodyModel> {
        message.shouldNotBeNull().shouldBe("Saving Limit...")
      }
      mobilePayService.setLimitCalls.awaitItem()
      awaitBody<FormBodyModel> {
        header.shouldNotBeNull().run {
          headline.shouldBe("You're all set")
          sublineModel.shouldNotBeNull().string.shouldBe(
            "Now you can spend up to $100.00 (₿100,000,000) per day with just your phone."
          )
        }
        clickPrimaryButton()
      }

      onSetLimitCalls.awaitItem().shouldBe(limit)
    }
  }
})
