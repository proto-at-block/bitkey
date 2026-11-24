package build.wallet.statemachine.coincontrol.list

import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine

/**
 * Lists every coin (UTXO) in the wallet, on an Available tab and a Locked tab. Tapping a coin opens
 * its details, where it can be labeled, locked and unlocked. Changes made there show in the tabs
 * as soon as the customer comes back.
 *
 * Only available while coin control is enabled.
 */
interface CoinListUiStateMachine : StateMachine<CoinListUiProps, ScreenModel>

/**
 * @property initialTab the tab that shows first.
 */
data class CoinListUiProps(
  val onBack: () -> Unit,
  val initialTab: CoinListTab = CoinListTab.Available,
)

/** The coin list's tabs, in the order they show. */
enum class CoinListTab {
  /** Coins that aren't locked, including pending ones. */
  Available,

  /** Locked coins, which can't be spent until they're unlocked. */
  Locked,
}
