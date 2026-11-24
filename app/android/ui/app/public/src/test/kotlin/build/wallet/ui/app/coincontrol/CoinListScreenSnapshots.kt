package build.wallet.ui.app.coincontrol

import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.statemachine.coincontrol.CoinRowModel
import build.wallet.statemachine.coincontrol.list.CoinListBodyModel
import build.wallet.statemachine.coincontrol.list.CoinListTab
import build.wallet.ui.app.core.form.FormScreen
import io.kotest.core.spec.style.FunSpec
import kotlinx.collections.immutable.toImmutableList

class CoinListScreenSnapshots : FunSpec({
  val paparazzi = paparazziExtension()

  test("coin list screen - available") {
    paparazzi.snapshot {
      FormScreen(
        coinListModel(
          selectedTab = CoinListTab.Available,
          coins = listOf(
            coin(id = "1", detailText = "Pending", amountText = "$63.73"),
            coin(id = "2", amountText = "$20.00", labelNames = listOf("Savings")),
            coin(id = "3", amountText = "$1,204.10", labelNames = listOf("Savings", "Non-KYC"))
          )
        )
      )
    }
  }

  test("coin list screen - locked") {
    paparazzi.snapshot {
      FormScreen(
        coinListModel(
          selectedTab = CoinListTab.Locked,
          coins = listOf(coin(id = "4", amountText = "$40.00", isFrozen = true))
        )
      )
    }
  }

  test("coin list screen - empty available tab") {
    paparazzi.snapshot {
      FormScreen(coinListModel(selectedTab = CoinListTab.Available, coins = emptyList()))
    }
  }

  test("coin list screen - empty locked tab") {
    paparazzi.snapshot {
      FormScreen(coinListModel(selectedTab = CoinListTab.Locked, coins = emptyList()))
    }
  }
})

private fun coinListModel(
  selectedTab: CoinListTab,
  coins: List<CoinRowModel>,
) = CoinListBodyModel(
  onBack = {},
  selectedTab = selectedTab,
  onSelectTab = {},
  coins = coins.toImmutableList()
)

private fun coin(
  id: String,
  amountText: String,
  detailText: String = "Oct 28 at 4:31 pm",
  labelNames: List<String> = emptyList(),
  isFrozen: Boolean = false,
) = CoinRowModel(
  id = id,
  titleText = "bc1q...6pcc",
  detailText = detailText,
  amountText = amountText,
  secondaryAmountText = "₿20,000",
  labelNames = labelNames.toImmutableList(),
  isFrozen = isFrozen,
  onClick = {}
)
