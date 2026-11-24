package build.wallet.ui.app.coincontrol

import build.wallet.feature.flags.CoinSlideToLock
import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.statemachine.coincontrol.detail.CoinDetailBodyModel
import build.wallet.statemachine.coincontrol.detail.CoinLabelOptionModel
import build.wallet.statemachine.coincontrol.detail.CoinLabelsSheetBodyModel
import build.wallet.statemachine.coincontrol.detail.CoinUnlockSheetBodyModel
import build.wallet.statemachine.core.SheetModel
import build.wallet.ui.app.paparazzi.snapshotSheet
import io.kotest.core.spec.style.FunSpec
import kotlinx.collections.immutable.toImmutableList

class CoinDetailScreenSnapshots : FunSpec({
  val paparazzi = paparazziExtension()

  test("coin detail screen - unlocked and unlabeled") {
    paparazzi.snapshot {
      CoinDetailScreen(coinDetailModel())
    }
  }

  test("coin detail screen - locked and labeled") {
    paparazzi.snapshot {
      CoinDetailScreen(
        coinDetailModel(
          labelNames = listOf("Savings", "Non-KYC"),
          isLocked = true
        )
      )
    }
  }

  test("coin detail screen - unconfirmed") {
    paparazzi.snapshot {
      CoinDetailScreen(
        coinDetailModel(
          receivedText = "Pending",
          confirmationsText = null
        )
      )
    }
  }

  test("coin detail screen - without an address or exchange rate") {
    paparazzi.snapshot {
      CoinDetailScreen(
        coinDetailModel(
          amountText = "₿30,000",
          secondaryAmountText = null,
          address = null
        )
      )
    }
  }

  test("coin detail screen - slide to lock - unlocked") {
    paparazzi.snapshot {
      CoinDetailScreen(slideToLockModel())
    }
  }

  test("coin detail screen - slide to lock - locked and labeled") {
    paparazzi.snapshot {
      CoinDetailScreen(
        slideToLockModel(
          labelNames = listOf("Savings", "Non-KYC"),
          isLocked = true
        )
      )
    }
  }

  test("coin detail screen - slider without the padlock") {
    paparazzi.snapshot {
      CoinDetailScreen(
        coinDetailModel(isLocked = true, slideToLock = CoinSlideToLock.Slider)
      )
    }
  }

  test("coin detail screen - waiting on an unlock") {
    paparazzi.snapshot {
      CoinDetailScreen(slideToLockModel(isLocked = true, isConfirmingUnlock = true))
    }
  }

  test("coin detail screen - sliding to lock") {
    paparazzi.snapshot {
      CoinDetailScreenMidSlide(slideToLockModel(), slid = 0.6f)
    }
  }

  test("coin detail screen - sliding to unlock") {
    paparazzi.snapshot {
      CoinDetailScreenMidSlide(slideToLockModel(isLocked = true), slid = 0.85f)
    }
  }

  test("coin detail screen - saving a lock") {
    paparazzi.snapshot {
      CoinDetailScreen(slideToLockModel(isLocked = true, isLockUpdating = true))
    }
  }

  test("coin labels sheet") {
    paparazzi.snapshotSheet(
      labelsSheet(
        labels = listOf(
          labelOption("Savings", isSelected = true),
          labelOption("Non-KYC", isSelected = true),
          labelOption("Cold storage", isSelected = false)
        )
      )
    )
  }

  test("coin labels sheet - no labels") {
    paparazzi.snapshotSheet(labelsSheet(labels = emptyList()))
  }

  test("coin labels sheet - linked to label management") {
    paparazzi.snapshotSheet(
      labelsSheet(
        labels = listOf(labelOption("Savings", isSelected = true)),
        onManageLabels = {}
      )
    )
  }

  test("coin unlock sheet") {
    paparazzi.snapshotSheet(
      SheetModel(
        onClosed = {},
        body = CoinUnlockSheetBodyModel(onBack = {}, onUnlock = {})
      )
    )
  }
})

private fun coinDetailModel(
  amountText: String = "$63.73",
  secondaryAmountText: String? = "0.00011334 BTC",
  address: String? = "bc1q42lja79elem0anu8q8s3h2n687re9jax556pcc",
  receivedText: String = "Oct 28 at 4:31 pm",
  confirmationsText: String? = "1,024 confirmations",
  labelNames: List<String> = emptyList(),
  isLocked: Boolean = false,
  isLockUpdating: Boolean = false,
  isConfirmingUnlock: Boolean = false,
  slideToLock: CoinSlideToLock = CoinSlideToLock.Off,
) = CoinDetailBodyModel(
  onBack = {},
  titleText = "Change",
  address = address,
  outputText = "c4f5...67be:0",
  receivedText = receivedText,
  confirmationsText = confirmationsText,
  amountText = amountText,
  secondaryAmountText = secondaryAmountText,
  createdByText = "db9d...1b64",
  labelNames = labelNames.toImmutableList(),
  isLocked = isLocked,
  isLockUpdating = isLockUpdating,
  isConfirmingUnlock = isConfirmingUnlock,
  isLeaving = false,
  slideToLock = slideToLock,
  onLockedChange = {},
  onEditLabels = {}
)

private fun slideToLockModel(
  labelNames: List<String> = emptyList(),
  isLocked: Boolean = false,
  isLockUpdating: Boolean = false,
  isConfirmingUnlock: Boolean = false,
) = coinDetailModel(
  labelNames = labelNames,
  isLocked = isLocked,
  isLockUpdating = isLockUpdating,
  isConfirmingUnlock = isConfirmingUnlock,
  slideToLock = CoinSlideToLock.SliderAndPadlock
)

private fun labelsSheet(
  labels: List<CoinLabelOptionModel>,
  onManageLabels: (() -> Unit)? = null,
) = SheetModel(
  onClosed = {},
  body = CoinLabelsSheetBodyModel(
    onBack = {},
    coinTitleText = "Change",
    coinAmountText = "$48.50",
    coinSecondaryAmountText = "0.030020 BTC",
    labels = labels.toImmutableList(),
    isSaving = false,
    onDone = {},
    onManageLabels = onManageLabels
  )
)

private fun labelOption(
  name: String,
  isSelected: Boolean,
) = CoinLabelOptionModel(id = name, name = name, isSelected = isSelected, onToggle = {})
