package build.wallet.statemachine.coincontrol.list

import androidx.compose.runtime.*
import bitkey.account.AccountConfigService
import build.wallet.bitcoin.address.OutputAddressDecoder
import build.wallet.bitcoin.metadata.CoinControlGate
import build.wallet.bitcoin.metadata.UtxoMetadataService
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.transactions.BitcoinTransaction.ConfirmationStatus.Confirmed
import build.wallet.bitcoin.utxo.WalletUtxo
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.money.exchange.CurrencyConverter
import build.wallet.money.exchange.ExchangeRateService
import build.wallet.money.formatter.MoneyDisplayFormatter
import build.wallet.statemachine.coincontrol.detail.CoinDetailUiProps
import build.wallet.statemachine.coincontrol.detail.CoinDetailUiStateMachine
import build.wallet.statemachine.coincontrol.list.CoinListEventTrackerScreenId.COIN_LIST_LOADING
import build.wallet.statemachine.coincontrol.list.CoinListEventTrackerScreenId.COIN_LIST_LOAD_ERROR
import build.wallet.statemachine.coincontrol.toCoinRowModel
import build.wallet.statemachine.core.ButtonDataModel
import build.wallet.statemachine.core.ErrorData
import build.wallet.statemachine.core.ErrorFormBodyModel
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.settings.SettingsAppSegment
import build.wallet.time.DateTimeFormatter
import build.wallet.time.TimeZoneProvider
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.mapBoth
import kotlinx.collections.immutable.toImmutableList

@BitkeyInject(ActivityScope::class)
class CoinListUiStateMachineImpl(
  private val utxoMetadataService: UtxoMetadataService,
  private val coinControlGate: CoinControlGate,
  private val moneyDisplayFormatter: MoneyDisplayFormatter,
  private val dateTimeFormatter: DateTimeFormatter,
  private val timeZoneProvider: TimeZoneProvider,
  private val accountConfigService: AccountConfigService,
  private val outputAddressDecoder: OutputAddressDecoder,
  private val exchangeRateService: ExchangeRateService,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val currencyConverter: CurrencyConverter,
  private val coinDetailUiStateMachine: CoinDetailUiStateMachine,
) : CoinListUiStateMachine {
  @Composable
  override fun model(props: CoinListUiProps): ScreenModel {
    // `null` until known, which doesn't leave the screen.
    val coinControlOn by remember { coinControlGate.isOn() }.collectAsState(initial = null)
    // The coin whose details are open, or `null` while the list shows.
    var detailsOutPoint by remember { mutableStateOf<WalletUtxoOutPoint?>(null) }
    // Open details handle coin control turning off themselves, waiting for any save before
    // they close.
    if (coinControlOn == false && detailsOutPoint == null) {
      // Callers gate entry on coin control being on; this keeps the screen unreachable if one
      // doesn't.
      LaunchedEffect("coin-control-disabled") { props.onBack() }
      return LoadingBodyModel(id = COIN_LIST_LOADING).asRootScreen()
    }

    // Collected while a coin's details are open too, so a lock changed there shows in the tabs
    // as soon as the customer comes back.
    val walletUtxosResult by remember { utxoMetadataService.walletUtxos() }
      .collectAsState(initial = Ok<WalletUtxos?>(null))
    var selectedTab by remember { mutableStateOf(props.initialTab) }

    detailsOutPoint?.let { outPoint ->
      return coinDetailUiStateMachine.model(
        // Label management (BKW-2777) isn't reachable from here yet.
        CoinDetailUiProps(outPoint = outPoint, onBack = { detailsOutPoint = null })
      )
    }

    return walletUtxosResult.mapBoth(
      success = { walletUtxos ->
        when (walletUtxos) {
          null -> LoadingBodyModel(id = COIN_LIST_LOADING, onBack = props.onBack).asRootScreen()
          else -> coinListModel(
            props = props,
            walletUtxos = walletUtxos,
            selectedTab = selectedTab,
            onSelectTab = { selectedTab = it },
            onShowDetails = { detailsOutPoint = it }
          )
        }
      },
      failure = { error -> loadErrorModel(props, error) }
    )
  }

  @Composable
  private fun coinListModel(
    props: CoinListUiProps,
    walletUtxos: WalletUtxos,
    selectedTab: CoinListTab,
    onSelectTab: (CoinListTab) -> Unit,
    onShowDetails: (WalletUtxoOutPoint) -> Unit,
  ): ScreenModel {
    val timeZone = remember { timeZoneProvider.current() }
    val network = remember { accountConfigService.activeOrDefaultConfig() }
      .collectAsState().value.bitcoinNetworkType
    val exchangeRates by remember { exchangeRateService.exchangeRates }.collectAsState()
    val fiatCurrency by remember { fiatCurrencyPreferenceRepository.fiatCurrencyPreference }
      .collectAsState()
    val coins = remember(walletUtxos, selectedTab) {
      walletUtxos.all
        .filter { it.isFrozen == (selectedTab == CoinListTab.Locked) }
        .sortedWith(NewestFirst)
    }
    val addressesByOutPoint = remember(coins, network) {
      coins.associate {
        it.outPoint to outputAddressDecoder.decode(it.utxo.txOut.scriptPubkey, network)
      }
    }

    return CoinListBodyModel(
      onBack = props.onBack,
      selectedTab = selectedTab,
      onSelectTab = onSelectTab,
      coins = coins.map { coin ->
        coin.toCoinRowModel(
          address = addressesByOutPoint[coin.outPoint],
          fiatAmount = currencyConverter.convert(coin.amount, fiatCurrency, exchangeRates),
          moneyDisplayFormatter = moneyDisplayFormatter,
          dateTimeFormatter = dateTimeFormatter,
          timeZone = timeZone,
          onClick = { onShowDetails(coin.outPoint) }
        )
      }.toImmutableList()
    ).asRootScreen()
  }

  private fun loadErrorModel(
    props: CoinListUiProps,
    error: UtxoMetadataServiceError,
  ): ScreenModel =
    ErrorFormBodyModel(
      title = "We couldn't load your coins",
      subline = "Go back and try again.",
      primaryButton = ButtonDataModel(text = "Go Back", onClick = props.onBack),
      eventTrackerScreenId = COIN_LIST_LOAD_ERROR,
      errorData = ErrorData(
        segment = SettingsAppSegment.CoinControl,
        actionDescription = "Loading the coin list",
        cause = error
      )
    ).asRootScreen()

  private companion object {
    /**
     * Pending coins come first, then confirmed coins from the newest block back. Outpoint breaks
     * ties so rows don't move between emissions. Sorting options are BKW-2780.
     */
    // Pending coins come first, then coins newest first. Confirmed coins without their
    // transaction have no time, so they come last.
    val NewestFirst: Comparator<WalletUtxo> =
      compareByDescending<WalletUtxo> {
        when {
          it.confirmedAt() != null -> it.confirmedAt()
          it.utxo.confirmationHeight != null -> Long.MIN_VALUE
          else -> Long.MAX_VALUE
        }
      }
        .thenBy { it.outPoint.txid.value }
        .thenBy { it.outPoint.vout }

    fun WalletUtxo.confirmedAt(): Long? =
      (sourceTransaction?.confirmationStatus as? Confirmed)?.blockTime?.timestamp
        ?.toEpochMilliseconds()
  }
}
