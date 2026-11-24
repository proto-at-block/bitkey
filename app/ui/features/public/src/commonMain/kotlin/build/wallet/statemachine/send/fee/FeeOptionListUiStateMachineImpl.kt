package build.wallet.statemachine.send.fee

import androidx.compose.runtime.*
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.metadata.FrozenOutPointsReader
import build.wallet.bitcoin.transactions.BitcoinWalletService
import build.wallet.bitcoin.transactions.EstimatedTransactionPriority.FASTEST
import build.wallet.bitcoin.transactions.spendableAmount
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.feature.flags.CoinControlFeatureFlag
import build.wallet.feature.isEnabled
import build.wallet.logging.logWarn
import build.wallet.money.BitcoinMoney
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.statemachine.core.form.FormMainContentModel.FeeOptionList
import com.github.michaelbull.result.getOrElse
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.map

@BitkeyInject(ActivityScope::class)
class FeeOptionListUiStateMachineImpl(
  private val feeOptionUiStateMachine: FeeOptionUiStateMachine,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val bitcoinWalletService: BitcoinWalletService,
  private val frozenOutPointsReader: FrozenOutPointsReader,
  private val coinControlFeatureFlag: CoinControlFeatureFlag,
) : FeeOptionListUiStateMachine {
  @Composable
  override fun model(props: FeeOptionListProps): FeeOptionList {
    var selectedPriority by remember { mutableStateOf(props.defaultPriority) }

    val fiatCurrency by fiatCurrencyPreferenceRepository.fiatCurrencyPreference.collectAsState()

    val transactionsData = remember { bitcoinWalletService.transactionsData() }
      .collectAsState().value

    val coinControlFlag by remember { coinControlFeatureFlag.flagValue() }.collectAsState()

    val spendableAmount = when {
      transactionsData == null -> BitcoinMoney.zero()
      // A selection is checked against its own total, and without coin control nothing is locked.
      props.selectedOutPoints.isNotEmpty() || !coinControlFlag.isEnabled() ->
        transactionsData.spendableAmount(props.selectedOutPoints)
      // Without a selection, locked coins can't pay for the send, so options they'd be needed for
      // are disabled. Until locks are read, every option is disabled, so Continue waits for them.
      else ->
        collectFrozenOutPoints()
          ?.let { transactionsData.unlockedSpendableAmount(props.selectedOutPoints, it) }
          ?: BitcoinMoney.zero()
    }

    return FeeOptionList(
      options = props.fees.keys.map { priority ->
        feeOptionUiStateMachine.model(
          props = FeeOptionProps(
            spendableAmount = spendableAmount,
            feeAmount = props.fees.getValue(priority).amount,
            transactionAmount = props.transactionBaseAmount,
            selected = selectedPriority == priority,
            estimatedTransactionPriority = priority,
            fiatCurrency = fiatCurrency,
            exchangeRates = props.exchangeRates,
            // when all fees equals and the priority to render is the top one, show this text
            showAllFeesEqualText = props.fees.values.distinct().size == 1 && priority == FASTEST,
            onClick = {
              selectedPriority = priority
              props.onOptionSelected(priority)
            }
          )
        )
      }.toImmutableList()
    )
  }

  /**
   * Returns the locked coins, or null until they're first read. If locks can't be read, this falls
   * back to none, so options are checked against the whole balance; the send still fails closed.
   */
  @Composable
  private fun collectFrozenOutPoints(): Set<BdkOutPoint>? {
    val frozenOutPoints: Set<BdkOutPoint>? by remember {
      frozenOutPointsReader.frozenOutPointsUpdates().map { result ->
        result.getOrElse { error ->
          logWarn(throwable = error) { "Couldn't read locked coins for fee options" }
          emptySet()
        }
      }
    }.collectAsState(initial = null)
    return frozenOutPoints
  }
}
