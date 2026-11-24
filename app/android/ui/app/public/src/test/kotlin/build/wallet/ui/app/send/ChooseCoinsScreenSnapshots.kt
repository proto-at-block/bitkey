package build.wallet.ui.app.send

import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.statemachine.coincontrol.CoinRowModel
import build.wallet.statemachine.coincontrol.CoinRowSelectionModel
import build.wallet.statemachine.send.choosecoins.ChooseCoinsBodyModel
import build.wallet.statemachine.send.choosecoins.ChooseCoinsSummaryModel
import build.wallet.ui.app.core.form.FormScreen
import io.kotest.core.spec.style.FunSpec
import kotlinx.collections.immutable.toImmutableList

class ChooseCoinsScreenSnapshots : FunSpec({
  val paparazzi = paparazziExtension()

  test("choose coins screen - selection covers the transfer") {
    paparazzi.snapshot {
      FormScreen(
        chooseCoinsModel(
          selected = setOf("savings", "received"),
          summary = ChooseCoinsSummaryModel(
            selectedText = "40,000 sats of 38,050 sats",
            selectedCountText = "2 coins",
            feeText = "3,050 sats",
            balanceText = "1,950 sats change",
            warningText = null
          ),
          canFinish = true
        )
      )
    }
  }

  test("choose coins screen - selection falls short") {
    paparazzi.snapshot {
      FormScreen(
        chooseCoinsModel(
          selected = setOf("received"),
          summary = ChooseCoinsSummaryModel(
            selectedText = "10,000 sats of 36,575 sats",
            selectedCountText = "1 coin",
            feeText = "1,575 sats",
            balanceText = "26,575 sats more needed",
            warningText = null
          ),
          canFinish = false
        )
      )
    }
  }

  test("choose coins screen - locked and pending coins") {
    paparazzi.snapshot {
      FormScreen(
        chooseCoinsModel(
          selected = emptySet(),
          summary = ChooseCoinsSummaryModel(
            selectedText = "0 sats of 36,575 sats",
            selectedCountText = "0 coins",
            feeText = "1,575 sats",
            balanceText = null,
            warningText = null
          ),
          canFinish = false,
          coinIds = setOf("frozen", "pending")
        )
      )
    }
  }

  test("choose coins screen - rows link to coin details") {
    paparazzi.snapshot {
      FormScreen(
        chooseCoinsModel(
          selected = setOf("savings"),
          summary = ChooseCoinsSummaryModel(
            selectedText = "30,000 sats of 36,575 sats",
            selectedCountText = "1 coin",
            feeText = "1,575 sats",
            balanceText = "6,575 sats more needed",
            warningText = null
          ),
          canFinish = false,
          coinIds = setOf("savings", "received", "frozen"),
          withDetails = true
        )
      )
    }
  }
})

private fun chooseCoinsModel(
  selected: Set<String>,
  summary: ChooseCoinsSummaryModel,
  canFinish: Boolean,
  coinIds: Set<String>? = null,
  withDetails: Boolean = false,
) = ChooseCoinsBodyModel(
  onBack = {},
  coins = listOf(
    coinRow(
      id = "savings",
      titleText = "bc1q...7m2x",
      amountText = "$21.00",
      secondaryAmountText = "30,000 sats",
      labelNames = listOf("Savings", "Non-KYC")
    ),
    coinRow(
      id = "received",
      titleText = "bc1q...k4pe",
      amountText = "$7.00",
      secondaryAmountText = "10,000 sats"
    ),
    coinRow(
      id = "change",
      titleText = "bc1q...9fz3",
      amountText = "$3.50",
      secondaryAmountText = "5,000 sats"
    ),
    coinRow(
      id = "pending",
      titleText = "bc1q...h2qa",
      detailText = "Pending",
      amountText = "$5.60",
      secondaryAmountText = "8,000 sats"
    ),
    coinRow(
      id = "frozen",
      titleText = "bc1q...u8dw",
      detailText = "Sep 2 at 4:47 pm",
      amountText = "$14.00",
      secondaryAmountText = "20,000 sats",
      labelNames = listOf("Cold storage"),
      isFrozen = true
    )
  ).filter { coinIds == null || it.id in coinIds }
    .map { it.copy(selection = it.selection?.copy(isSelected = it.id in selected)) }
    .map { if (withDetails) it.copy(onShowDetails = {}) else it }
    .toImmutableList(),
  summary = summary,
  canFinish = canFinish,
  onDone = {},
  onUseAutomatic = {}
)

private fun coinRow(
  id: String,
  titleText: String,
  amountText: String,
  secondaryAmountText: String,
  detailText: String = "Oct 28 at 10:11 am",
  labelNames: List<String> = emptyList(),
  isFrozen: Boolean = false,
  isEnabled: Boolean = !isFrozen,
) = CoinRowModel(
  id = id,
  titleText = titleText,
  detailText = detailText,
  amountText = amountText,
  secondaryAmountText = secondaryAmountText,
  labelNames = labelNames.toImmutableList(),
  isFrozen = isFrozen,
  selection = CoinRowSelectionModel(isSelected = false, isEnabled = isEnabled, onToggle = {})
)
