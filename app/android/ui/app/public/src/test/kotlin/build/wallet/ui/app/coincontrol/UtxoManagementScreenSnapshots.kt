package build.wallet.ui.app.coincontrol

import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.statemachine.coincontrol.management.DisableCoinControlSheetBodyModel
import build.wallet.statemachine.coincontrol.management.UtxoManagementBodyModel
import build.wallet.statemachine.core.SheetModel
import build.wallet.ui.app.core.form.FormScreen
import build.wallet.ui.app.paparazzi.snapshotSheet
import io.kotest.core.spec.style.FunSpec

class UtxoManagementScreenSnapshots : FunSpec({
  val paparazzi = paparazziExtension()

  test("utxo management screen - coin control on") {
    paparazzi.snapshot {
      FormScreen(utxoManagementModel(isCoinControlEnabled = true))
    }
  }

  test("utxo management screen - coin control off") {
    paparazzi.snapshot {
      FormScreen(utxoManagementModel(isCoinControlEnabled = false))
    }
  }

  test("disable coin control sheet") {
    paparazzi.snapshotSheet(disableSheet(lockedCount = 3))
  }

  test("disable coin control sheet - one locked coin") {
    paparazzi.snapshotSheet(disableSheet(lockedCount = 1))
  }

  test("disable coin control sheet - unlocking") {
    paparazzi.snapshotSheet(disableSheet(lockedCount = 3, isUnlocking = true))
  }
})

private fun utxoManagementModel(isCoinControlEnabled: Boolean) = UtxoManagementBodyModel(
  onBack = {},
  onStartConsolidation = {},
  isConsolidationAvailable = true,
  isCoinControlEnabled = isCoinControlEnabled,
  isCoinControlUpdating = false,
  showsCoinControlRows = isCoinControlEnabled,
  onCoinControlChange = {},
  coinCountText = "12",
  labelCountText = "4",
  onShowCoins = {},
  onShowLabels = {}
)

private fun disableSheet(
  lockedCount: Int,
  isUnlocking: Boolean = false,
) = SheetModel(
  onClosed = {},
  body = DisableCoinControlSheetBodyModel(
    onBack = {},
    lockedCount = lockedCount,
    isUnlocking = isUnlocking,
    onUnlockAllAndDisable = {}
  )
)
