package build.wallet.statemachine.send.choosecoins

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import bitkey.account.AccountConfigService
import build.wallet.bdk.bindings.BdkOutPoint
import build.wallet.bitcoin.address.OutputAddressDecoder
import build.wallet.bitcoin.blockchain.BitcoinBlockchain
import build.wallet.bitcoin.metadata.CoinControlGate
import build.wallet.bitcoin.metadata.UtxoMetadataService
import build.wallet.bitcoin.metadata.UtxoMetadataServiceError
import build.wallet.bitcoin.metadata.WalletUtxoOutPoint
import build.wallet.bitcoin.metadata.toWalletUtxoOutPoint
import build.wallet.bitcoin.utxo.SelectableUtxo
import build.wallet.bitcoin.utxo.SelectedUtxoRowState
import build.wallet.bitcoin.utxo.UtxoSelectionCalculator
import build.wallet.bitcoin.utxo.UtxoSelectionConfirmationStatus
import build.wallet.bitcoin.utxo.UtxoSelectionEligibilityReason.ImmatureCoinbase
import build.wallet.bitcoin.utxo.UtxoSelectionInvalidReason.CannotEstimateFee
import build.wallet.bitcoin.utxo.UtxoSelectionState
import build.wallet.bitcoin.utxo.calculateAtFeeRate
import build.wallet.bitcoin.utxo.WalletUtxos
import build.wallet.bitcoin.utxo.toSelectableUtxos
import build.wallet.di.ActivityScope
import build.wallet.di.BitkeyInject
import build.wallet.money.display.FiatCurrencyPreferenceRepository
import build.wallet.money.exchange.CurrencyConverter
import build.wallet.money.exchange.ExchangeRateService
import build.wallet.money.formatter.MoneyDisplayFormatter
import build.wallet.statemachine.coincontrol.CoinRowSelectionModel
import build.wallet.statemachine.coincontrol.detail.CoinDetailUiProps
import build.wallet.statemachine.coincontrol.detail.CoinDetailUiStateMachine
import build.wallet.statemachine.coincontrol.toCoinRowModel
import build.wallet.statemachine.core.ButtonDataModel
import build.wallet.statemachine.core.ErrorData
import build.wallet.statemachine.core.ErrorFormBodyModel
import build.wallet.statemachine.core.LoadingBodyModel
import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.root.ChainTipRefreshInterval
import build.wallet.statemachine.send.SendAppSegment
import build.wallet.time.DateTimeFormatter
import build.wallet.time.TimeZoneProvider
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.mapBoth
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.delay

@BitkeyInject(ActivityScope::class)
class ChooseCoinsUiStateMachineImpl(
  private val utxoMetadataService: UtxoMetadataService,
  private val coinControlGate: CoinControlGate,
  private val moneyDisplayFormatter: MoneyDisplayFormatter,
  private val dateTimeFormatter: DateTimeFormatter,
  private val timeZoneProvider: TimeZoneProvider,
  private val bitcoinBlockchain: BitcoinBlockchain,
  private val chainTipRefreshInterval: ChainTipRefreshInterval,
  private val accountConfigService: AccountConfigService,
  private val outputAddressDecoder: OutputAddressDecoder,
  private val exchangeRateService: ExchangeRateService,
  private val fiatCurrencyPreferenceRepository: FiatCurrencyPreferenceRepository,
  private val currencyConverter: CurrencyConverter,
  private val coinDetailUiStateMachine: CoinDetailUiStateMachine,
) : ChooseCoinsUiStateMachine {
  @Composable
  override fun model(props: ChooseCoinsUiProps): ScreenModel {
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
      return LoadingBodyModel(id = ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_LOADING)
        .asModalFullScreen()
    }

    var walletUtxosResult by remember {
      mutableStateOf<Result<WalletUtxos?, UtxoMetadataServiceError>>(Ok(null))
    }
    var selectedOutPoints by remember { mutableStateOf(props.currentSelection.toImmutableSet()) }
    // Used to tell which coinbase coins are mature. It's only read when the wallet has coinbase
    // coins, and it's null until then. While it's null, or if it can't be read, coinbase coins
    // can't be chosen.
    var chainTipHeight by remember { mutableStateOf<Long?>(null) }
    val latestProps by rememberUpdatedState(props)

    LaunchedEffect("load-coins") {
      utxoMetadataService.walletUtxos().collect { result ->
        // Drop coins that are frozen, spent or immature coinbase from the selection for good, in
        // the same update that shows them, so a coin that becomes selectable again stays
        // deselected until the customer picks it.
        Snapshot.withMutableSnapshot {
          result.get()?.let { walletUtxos ->
            selectedOutPoints = selectedOutPoints.retainedIn(walletUtxos, chainTipHeight)
          }
          walletUtxosResult = result
        }
      }
    }

    val hasCoinbase = walletUtxosResult.get()?.all?.any { it.utxo.isCoinbase } == true
    // Coins are shown without waiting for the tip. While the wallet has coinbase coins, the tip
    // is read again on an interval, because a sync that leaves the coins unchanged doesn't update
    // them. That way a coin that matures, or a read that failed, is picked up without reopening
    // the screen. A failed read keeps the last tip that was read, or leaves it unknown, so a failed
    // first read doesn't drop coinbase coins from the selection.
    LaunchedEffect(hasCoinbase) {
      if (!hasCoinbase) return@LaunchedEffect
      while (true) {
        val tipHeight = bitcoinBlockchain.getLatestBlockHeight().get() ?: chainTipHeight
        Snapshot.withMutableSnapshot {
          chainTipHeight = tipHeight
          walletUtxosResult.get()?.let { walletUtxos ->
            selectedOutPoints = selectedOutPoints.retainedIn(walletUtxos, tipHeight)
          }
        }
        delay(chainTipRefreshInterval.value)
      }
    }

    // The coins and selection above stay loaded while details are open, so a coin locked there
    // leaves the selection and shows as locked on the way back.
    detailsOutPoint?.let { outPoint ->
      return coinDetailUiStateMachine.model(
        CoinDetailUiProps(outPoint = outPoint, onBack = { detailsOutPoint = null })
      )
    }

    return walletUtxosResult.mapBoth(
      success = { walletUtxos ->
        when (walletUtxos) {
          null -> LoadingBodyModel(
            id = ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_LOADING,
            onBack = props.onBack
          ).asModalFullScreen()
          else -> chooseCoinsModel(
            props = props,
            walletUtxos = walletUtxos,
            chainTipHeight = chainTipHeight,
            selectedOutPoints = selectedOutPoints,
            onToggle = { outPoint ->
              // Toggles apply to the latest coins and selection, so two taps before the screen
              // updates both count. A selected coin can always be deselected, including a
              // coinbase coin kept while the tip loads, but only selectable coins can be added.
              val selectable = walletUtxosResult.get()
                ?.selectableOutPoints(chainTipHeight ?: 0L)
                .orEmpty()
              selectedOutPoints = when (outPoint) {
                in selectedOutPoints -> selectedOutPoints - outPoint
                in selectable -> selectedOutPoints + outPoint
                else -> selectedOutPoints
              }.toImmutableSet()
            },
            onShowDetails = { detailsOutPoint = it },
            onDone = {
              // Done resolves against the latest coins and selection too, so a tap that lands
              // before the screen updates can't hand back coins the customer just deselected, or
              // a selection that no longer covers the transfer or that the send already rejected.
              walletUtxosResult.get()
                ?.selectionState(chainTipHeight ?: 0L, selectedOutPoints, latestProps)
                ?.takeIf { it.canProceed && !it.isRejectedBy(latestProps) }
                ?.let { latestProps.onCoinsChosen(it.selectedOutPoints) }
            }
          )
        }
      },
      failure = { error -> loadErrorModel(props, error) }
    )
  }

  @Composable
  private fun chooseCoinsModel(
    props: ChooseCoinsUiProps,
    walletUtxos: WalletUtxos,
    chainTipHeight: Long?,
    selectedOutPoints: ImmutableSet<BdkOutPoint>,
    onToggle: (BdkOutPoint) -> Unit,
    onShowDetails: (WalletUtxoOutPoint) -> Unit,
    onDone: () -> Unit,
  ): ScreenModel {
    // Frozen and immature coinbase coins are listed even though they can't be chosen.
    val coins = remember(walletUtxos, chainTipHeight) {
      walletUtxos.toSelectableUtxos(chainTipHeight ?: 0L)
        .sortedWith(coinOrder(isTipKnown = chainTipHeight != null))
    }
    val timeZone = remember { timeZoneProvider.current() }
    val walletUtxosByOutPoint = remember(walletUtxos) {
      walletUtxos.all.associateBy { it.outPoint }
    }
    val network = remember { accountConfigService.activeOrDefaultConfig() }
      .collectAsState().value.bitcoinNetworkType
    val addressesByOutPoint = remember(walletUtxos, network) {
      walletUtxos.all.associate {
        it.outPoint to outputAddressDecoder.decode(it.utxo.txOut.scriptPubkey, network)
      }
    }
    val exchangeRates by remember { exchangeRateService.exchangeRates }.collectAsState()
    val fiatCurrency by remember { fiatCurrencyPreferenceRepository.fiatCurrencyPreference }
      .collectAsState()
    val selectionState = coins.selectionState(selectedOutPoints, props)
    val isInsufficient = selectionState.isRejectedBy(props)

    return ChooseCoinsBodyModel(
      onBack = props.onBack,
      coins = selectionState.utxos.mapNotNull { row ->
        walletUtxosByOutPoint[row.outPoint.toWalletUtxoOutPoint()]?.let { utxo ->
          utxo.toCoinRowModel(
            address = addressesByOutPoint[utxo.outPoint],
            fiatAmount = currencyConverter.convert(utxo.amount, fiatCurrency, exchangeRates),
            moneyDisplayFormatter = moneyDisplayFormatter,
            dateTimeFormatter = dateTimeFormatter,
            timeZone = timeZone,
            selection = row.toSelectionModel(onToggle),
            onShowDetails = { onShowDetails(utxo.outPoint) }
          )
        }
      }.toImmutableList(),
      summary = selectionState.toSummaryModel(isInsufficient),
      canFinish = selectionState.canProceed && !isInsufficient,
      onDone = onDone,
      onUseAutomatic = props.onUseAutomatic
    ).asModalFullScreen()
  }

  private fun SelectedUtxoRowState.toSelectionModel(onToggle: (BdkOutPoint) -> Unit) =
    CoinRowSelectionModel(
      isSelected = isSelected,
      // A selected coin stays enabled so it can be deselected, even if it can't be chosen again.
      isEnabled = isSelectable || isSelected,
      onToggle = { onToggle(outPoint) }
    )

  private fun UtxoSelectionState.toSummaryModel(isInsufficient: Boolean): ChooseCoinsSummaryModel {
    val selectedAmountText = moneyDisplayFormatter.format(selectedAmount)
    return ChooseCoinsSummaryModel(
      selectedText = when (val required = requiredAmount) {
        null -> selectedAmountText
        else -> "$selectedAmountText of ${moneyDisplayFormatter.format(required)}"
      },
      selectedCountText = when (selectedCount) {
        1 -> "1 coin"
        else -> "$selectedCount coins"
      },
      feeText = estimatedFee?.let(moneyDisplayFormatter::format),
      balanceText = when (selectedCount) {
        0 -> null
        else ->
          shortfall?.takeIf { it.isPositive }
            ?.let { "${moneyDisplayFormatter.format(it)} more needed" }
            ?: estimatedChange?.takeIf { it.isPositive }
              ?.let { "${moneyDisplayFormatter.format(it)} change" }
      },
      warningText = when {
        CannotEstimateFee in invalidReasons -> "Network fees are unavailable right now."
        isInsufficient ->
          "These coins don't cover the amount plus the network fee. " +
            "Choose more coins, or use Auto select."
        else -> null
      }
    )
  }

  private fun loadErrorModel(
    props: ChooseCoinsUiProps,
    error: UtxoMetadataServiceError,
  ): ScreenModel =
    ErrorFormBodyModel(
      title = "We couldn't load your coins",
      subline = "Go back and try again.",
      primaryButton = ButtonDataModel(text = "Go Back", onClick = props.onBack),
      eventTrackerScreenId = ChooseCoinsEventTrackerScreenId.SEND_CHOOSE_COINS_LOAD_ERROR,
      errorData = ErrorData(
        segment = SendAppSegment,
        actionDescription = "Loading coins to choose for a transfer",
        cause = error
      )
    ).asModalFullScreen()

  private fun WalletUtxos.selectionState(
    chainTipHeight: Long,
    selectedOutPoints: Set<BdkOutPoint>,
    props: ChooseCoinsUiProps,
  ): UtxoSelectionState =
    toSelectableUtxos(chainTipHeight).selectionState(selectedOutPoints, props)

  private fun List<SelectableUtxo>.selectionState(
    selectedOutPoints: Set<BdkOutPoint>,
    props: ChooseCoinsUiProps,
  ): UtxoSelectionState =
    UtxoSelectionCalculator.calculateAtFeeRate(
      utxos = this,
      selectedOutPoints = selectedOutPoints,
      sendAmount = props.sendAmount,
      feeRate = props.feeRate
    )

  /**
   * Whether the send already found these exact coins can't fund the transfer (see
   * [ChooseCoinsUiProps.insufficientSelection]).
   */
  private fun UtxoSelectionState.isRejectedBy(props: ChooseCoinsUiProps): Boolean =
    selectedOutPoints.isNotEmpty() && selectedOutPoints == props.insufficientSelection

  /**
   * Coins the customer can choose: not frozen, unspent and not immature coinbase, whether
   * confirmed or pending.
   */
  private fun WalletUtxos.selectableOutPoints(chainTipHeight: Long): Set<BdkOutPoint> =
    toSelectableUtxos(chainTipHeight).filter { it.isSelectable }.map { it.outPoint }.toSet()

  /**
   * The part of this selection that can stay selected with [walletUtxos]. Until [chainTipHeight]
   * is read, coinbase coins are kept, so a mature one isn't dropped before its maturity is known.
   */
  private fun ImmutableSet<BdkOutPoint>.retainedIn(
    walletUtxos: WalletUtxos,
    chainTipHeight: Long?,
  ): ImmutableSet<BdkOutPoint> {
    val retainable = walletUtxos.toSelectableUtxos(chainTipHeight ?: 0L)
      .filter { coin ->
        coin.eligibilityReasons.all { chainTipHeight == null && it == ImmatureCoinbase }
      }
      .map { it.outPoint }
      .toSet()
    return filter { it in retainable }.toImmutableSet()
  }

  private companion object {
    /**
     * Coins that can be chosen come first, then frozen ones. Within each, confirmed coins come
     * before pending ones, largest first, so the likeliest picks are at the top. Outpoint breaks
     * ties so rows don't move between emissions.
     *
     * Until the tip is known, a coinbase coin that's only held back because its maturity is
     * unknown sorts with the coins that can be chosen, so mature ones don't move once the tip
     * loads.
     */
    fun coinOrder(isTipKnown: Boolean): Comparator<SelectableUtxo> =
      compareBy<SelectableUtxo> {
        !it.isSelectable && (isTipKnown || it.eligibilityReasons != setOf(ImmatureCoinbase))
      }
        .thenBy { it.confirmationStatus == UtxoSelectionConfirmationStatus.Unconfirmed }
        .thenByDescending { it.amount.value }
        .thenBy { it.outPoint.txid }
        .thenBy { it.outPoint.vout }
  }
}
