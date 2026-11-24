package build.wallet.ui.app.send

import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.statemachine.send.LockedBalanceSheetModel
import build.wallet.ui.app.paparazzi.snapshotSheet
import io.kotest.core.spec.style.FunSpec

class LockedBalanceSheetSnapshots : FunSpec({
  val paparazzi = paparazziExtension()

  test("locked balance sheet") {
    paparazzi.snapshotSheet(
      LockedBalanceSheetModel(
        onBack = {},
        lockedAmountText = "$2,000.00 of $32,000.00",
        lockedFraction = 0.0625f,
        onManageCoins = {}
      )
    )
  }

  test("locked balance sheet - without coin list") {
    paparazzi.snapshotSheet(
      LockedBalanceSheetModel(
        onBack = {},
        lockedAmountText = "$2,000.00 of $32,000.00",
        lockedFraction = 0.0625f,
        onManageCoins = null
      )
    )
  }
})
