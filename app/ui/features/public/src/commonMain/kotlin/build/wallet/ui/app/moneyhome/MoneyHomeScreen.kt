package build.wallet.ui.app.moneyhome

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import build.wallet.coachmark.CoachmarkIdentifier
import build.wallet.statemachine.core.list.ListModel
import build.wallet.statemachine.home.full.HomeTab
import build.wallet.statemachine.moneyhome.MoneyHomeBodyModel
import build.wallet.statemachine.moneyhome.MoneyHomeButtonsModel
import build.wallet.statemachine.moneyhome.card.CardListModel
import build.wallet.statemachine.moneyhome.card.gettingstarted.GettingStartedSectionModel
import build.wallet.ui.app.moneyhome.gettingstarted.GettingStartedSection
import build.wallet.statemachine.moneyhome.lite.LiteMoneyHomeBodyModel
import build.wallet.statemachine.core.Icon
import build.wallet.ui.app.VerticalBarItem
import build.wallet.ui.app.VerticalBarMenu
import build.wallet.ui.app.VerticalBarModel
import build.wallet.ui.app.VerticalBarTabId
import build.wallet.ui.app.homeVerticalBarTabs
import build.wallet.ui.app.moneyhome.card.Card
import build.wallet.ui.app.showInVerticalBar
import build.wallet.ui.app.verticalBarSettings
import build.wallet.ui.components.amount.HeroAmount
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.button.ButtonContentsList
import build.wallet.ui.components.button.RowOfButtons
import build.wallet.ui.components.coachmark.CoachmarkPresenter
import build.wallet.ui.components.icon.IconButton
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.Divider
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.LocalHasSideStatusBar
import build.wallet.ui.components.layout.TwoPaneContentWithFooter
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.components.refresh.PullToRefreshBox
import build.wallet.ui.components.tabbar.Tab
import build.wallet.ui.components.tabbar.TabBar
import build.wallet.ui.components.tabbar.tabBarHeight
import build.wallet.ui.components.tabbar.verticalBarTabsBottomPadding
import build.wallet.ui.components.toolbar.collapsibleToolbarTopPadding
import build.wallet.ui.components.toolbar.Toolbar
import build.wallet.ui.components.toolbar.ToolbarAccessory
import build.wallet.ui.compose.thenIf
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.icon.IconBackgroundType
import build.wallet.ui.model.icon.IconButtonModel
import build.wallet.ui.model.icon.IconImage
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

@Composable
fun MoneyHomeScreen(
  modifier: Modifier = Modifier,
  model: MoneyHomeBodyModel,
) {
  val listState = rememberLazyListState()
  // The expanded layout's panes keep their own scroll positions rather than sharing the compact
  // list's, which is longer. They're remembered here, above the Compact/Expanded branch, so each
  // layout's position survives folding and unfolding, and a position in recent activity carries
  // across (see CarryActivityScrollAcrossLayouts).
  val balancePaneListState = rememberLazyListState()
  val transactionsListState = rememberLazyListState()
  val animatedSection = rememberAnimatedSection(model.gettingStartedSection)
  // Where the BIP 177 coachmark goes, just below the balance. It changes as the balance scrolls,
  // so it's read only when placing the coachmark, not in composition.
  var balanceCoachmarkY by remember { mutableStateOf<Int?>(null) }
  var moneyHomeYInRoot by remember {
    mutableFloatStateOf(0f)
  }
  val tabBarSpacerHeight = tabBarHeight() + 36.dp

  // Pieces shared by the compact and expanded layouts, so both position coachmarks the same way.
  val coachmark: @Composable () -> Unit = {
    model.coachmark?.let { coachmarkModel ->
      when (coachmarkModel.identifier) {
        CoachmarkIdentifier.PrivateWalletHomeCoachmark ->
          CoachmarkPresenter(
            model = coachmarkModel,
            modifier = Modifier.padding(bottom = tabBarHeight()),
            alignment = Alignment.BottomStart
          )
        CoachmarkIdentifier.Bip177Coachmark ->
          CoachmarkPresenter(
            model = coachmarkModel,
            modifier = Modifier.layout { measurable, constraints ->
              val placeable = measurable.measure(constraints)
              layout(placeable.width, placeable.height) {
                balanceCoachmarkY?.let { placeable.place(0, it) }
              }
            }
          )
        else -> Unit
      }
    }
  }
  val balanceAndButtons: @Composable (showButtons: Boolean) -> Unit = { showButtons ->
    val hasBalanceCoachmark = remember(model.coachmark) {
      model.coachmark?.identifier == CoachmarkIdentifier.Bip177Coachmark
    }
    MoneyHomeBalanceAndButtons(
      model = model,
      showButtons = showButtons,
      hasBalanceCoachmark = hasBalanceCoachmark,
      onHeroAmountPositioned = { layoutCoordinates ->
        val positionInRoot = layoutCoordinates.positionInRoot()
        val size = layoutCoordinates.size
        balanceCoachmarkY = (positionInRoot.y - moneyHomeYInRoot + size.height).roundToInt()
      }
    )
  }
  val tabBar: @Composable (Modifier) -> Unit = { tabBarModifier ->
    MoneyHomeTabBar(
      modifier = tabBarModifier,
      model = model
    )
  }

  BoxWithConstraints(modifier = modifier) {
    val isExpanded = layoutWidthClass == LayoutWidthClass.Expanded
    CarryActivityScrollAcrossLayouts(
      isExpanded = isExpanded,
      compactListState = listState,
      activityListState = transactionsListState,
      enabled = model.transactionsModel != null
    )
    // Shown from above the Compact/Expanded branch, so the bar keeps one owner while folding and
    // unfolding.
    val showsVerticalBar = showMoneyHomeInVerticalBar(model)
    val showsMoneyMovementButtons = !showsVerticalBar ||
      model.buttonsModel !is MoneyHomeButtonsModel.MoneyMovementButtonsModel
    if (isExpanded) {
      MoneyHomeScreenTwoPane(
        model = model,
        showsVerticalBar = showsVerticalBar,
        balanceListState = balancePaneListState,
        transactionsListState = transactionsListState,
        animatedSection = animatedSection,
        tabBarHeight = tabBarSpacerHeight,
        onPositionedInRoot = { y -> moneyHomeYInRoot = y },
        coachmarkPointsAtTabBar =
          model.coachmark?.identifier == CoachmarkIdentifier.PrivateWalletHomeCoachmark,
        coachmark = coachmark,
        balanceAndButtons = balanceAndButtons,
        tabBar = tabBar
      )
    } else {
      PullToRefreshBox(
        refreshing = model.isRefreshing,
        onRefresh = model.onRefresh,
        modifier = Modifier
          .fillMaxSize()
          .background(WalletTheme.colors.background)
          .onGloballyPositioned { layoutCoordinates ->
            moneyHomeYInRoot = layoutCoordinates.positionInRoot().y
          }
      ) {
        // Display a coachmark if needed
        coachmark()

        // Beside a side status bar (the folded iPhone Duo), Getting Started's tiles scroll in from
        // the edges of the screen's content, where the strip begins.
        val tilesRunToEdges = LocalHasSideStatusBar.current

        LazyColumn(
          modifier = Modifier.fillMaxSize(),
          horizontalAlignment = Alignment.Start,
          state = listState
        ) {
          // Header
          item {
            MoneyHomeHeader()
          }

          // Balance + buttons
          item {
            balanceAndButtons(showsMoneyMovementButtons)
          }

          // No UI between the action buttons and the tx list so show a divider.
          // Use the retained animatedSection so the divider doesn't pop in while the
          // Getting Started section is still animating out.
          if (model.cardsModel.cards.isEmpty() &&
            animatedSection == null &&
            model.transactionsModel != null
          ) {
            item {
              Divider(
                modifier = Modifier
                  .padding(horizontal = 20.dp)
                  .padding(top = 16.dp)
              )
            }
          }

          moneyHomeCardItems(
            cardsModel = model.cardsModel,
            animatedSection = animatedSection,
            horizontalPadding = MONEY_HOME_HORIZONTAL_PADDING,
            tilesRunToEdges = tilesRunToEdges
          )

          model.transactionsModel?.let { transactionsModel ->
            item {
              Transactions(
                model = transactionsModel,
                seeAllButtonModel = model.seeAllButtonModel,
                hideValue = model.hideBalance
              )
            }
          }

          item {
            Spacer(
              Modifier.height(
                if (showsVerticalBar) verticalBarTabsBottomPadding() else tabBarSpacerHeight
              )
            )
          }
        }

        MoneyHomeOverlayToolbar(
          trailingToolbarAccessoryModel = model.trailingToolbarAccessoryModel,
          // Settings is in the vertical bar instead.
          showsTrailingAccessory = !showsVerticalBar
        )

        if (!showsVerticalBar) {
          tabBar(Modifier.align(Alignment.BottomCenter))
        }
      }
    }
  }
}

/**
 * Money Home on an expanded window, such as the unfolded iPhone Duo.
 *
 * The left pane holds the balance, the money-movement buttons (sized from the pane) and cards,
 * vertically centered while they fit, with the Bitcoin price card among them. The right pane holds
 * Getting Started and recent activity. Each pane is its own [LazyColumn] and scrolls
 * independently beneath the shared toolbar. The tab bar floats at the bottom of the right pane with
 * its pill centered, and both panes keep the same bottom spacer, so nothing hides behind it and
 * the balance stays centered. With [showsVerticalBar], the tabs, the money-movement buttons and
 * settings are in the system's vertical bar instead (see [showMoneyHomeInVerticalBar]).
 *
 * The right pane is kept while transactions are still loading so the layout doesn't jump when
 * they arrive.
 */
// The coachmark only changes panes when a different coachmark is shown, which should start
// fresh.
@Suppress("ContentSlotReused")
@Composable
private fun MoneyHomeScreenTwoPane(
  model: MoneyHomeBodyModel,
  showsVerticalBar: Boolean,
  balanceListState: LazyListState,
  transactionsListState: LazyListState,
  animatedSection: AnimatedSection?,
  tabBarHeight: Dp,
  onPositionedInRoot: (Float) -> Unit,
  coachmarkPointsAtTabBar: Boolean,
  coachmark: @Composable () -> Unit,
  balanceAndButtons: @Composable (showButtons: Boolean) -> Unit,
  tabBar: @Composable (Modifier) -> Unit,
) {
  var endInRoot by remember { mutableFloatStateOf(0f) }

  val moneyMovementButtons = model.buttonsModel as? MoneyHomeButtonsModel.MoneyMovementButtonsModel
  val bottomSpacerHeight =
    if (showsVerticalBar) verticalBarTabsBottomPadding() else tabBarHeight

  PullToRefreshBox(
    refreshing = model.isRefreshing,
    onRefresh = model.onRefresh,
    modifier = Modifier
      .fillMaxSize()
      .background(WalletTheme.colors.background)
      .onGloballyPositioned { layoutCoordinates ->
        onPositionedInRoot(layoutCoordinates.positionInRoot().y)
        endInRoot = layoutCoordinates.positionInRoot().x + layoutCoordinates.size.width
      }
  ) {
    if (model.coachmark != null) {
      // Coachmarks sit over what they point at: the balance in the left pane, or the tab bar in
      // the right pane.
      TwoPaneRow(
        modifier = Modifier.zIndex(Float.MAX_VALUE),
        start = { if (!coachmarkPointsAtTabBar) coachmark() },
        end = { if (coachmarkPointsAtTabBar) coachmark() }
      )
    }

    TwoPaneRow(
      start = {
        LazyColumn(
          modifier = Modifier.fillMaxSize(),
          horizontalAlignment = Alignment.Start,
          // Centered between the toolbar and tab bar spacers while it fits; scrolls when it doesn't.
          verticalArrangement = Arrangement.Center,
          state = balanceListState
        ) {
          item {
            MoneyHomeHeader()
          }

          item {
            balanceAndButtons(!(showsVerticalBar && moneyMovementButtons != null))
          }

          // Getting Started is at the top of the right pane instead.
          moneyHomeCardItems(
            cardsModel = model.cardsModel,
            animatedSection = null,
            horizontalPadding = 0.dp
          )

          item {
            Spacer(Modifier.height(bottomSpacerHeight))
          }
        }
      },
      end = {
        // The list runs past the pane to Money Home's edge, where a side status bar begins, so
        // Getting Started's tiles can scroll in from there. Everything else keeps to the pane.
        val endBleed = rememberEndBleedTo(endInRoot)
        LazyColumn(
          modifier = Modifier
            .fillMaxSize()
            .extendEnd(endBleed),
          horizontalAlignment = Alignment.Start,
          contentPadding = PaddingValues(end = endBleed),
          state = transactionsListState
        ) {
          item {
            MoneyHomeHeader()
          }

          gettingStartedSectionItem(
            animatedSection = animatedSection,
            horizontalPadding = 0.dp,
            endBleed = endBleed,
            tilesRunToEdges = true
          )

          model.transactionsModel?.let { transactionsModel ->
            item {
              Transactions(
                model = transactionsModel,
                seeAllButtonModel = model.seeAllButtonModel,
                hideValue = model.hideBalance,
                horizontalPadding = 0.dp
              )
            }
          }

          item {
            Spacer(Modifier.height(bottomSpacerHeight))
          }
        }
      }
    )

    MoneyHomeOverlayToolbar(
      trailingToolbarAccessoryModel = model.trailingToolbarAccessoryModel,
      capContentWidth = true,
      // Settings is in the vertical bar instead.
      showsTrailingAccessory = !showsVerticalBar
    )

    if (!showsVerticalBar) {
      // Centered under the right pane, like the actions at the bottom of other two-pane screens.
      TwoPaneRow(
        start = {},
        end = { tabBar(Modifier.align(Alignment.BottomCenter)) }
      )
    }
  }
}

/**
 * Beside a side status bar, puts the tabs in the system's vertical bar, with the money-movement
 * buttons in a Move money menu above them, and settings at the top, folded or unfolded. Returns
 * whether it did, so the layout leaves out its own copies of them.
 */
@Composable
private fun showMoneyHomeInVerticalBar(model: MoneyHomeBodyModel): Boolean {
  val moneyMovementButtons = model.buttonsModel as? MoneyHomeButtonsModel.MoneyMovementButtonsModel
  return showInVerticalBar(
    VerticalBarModel(
      tabs = homeVerticalBarTabs(
        selected = VerticalBarTabId.MONEY_HOME,
        onMoneyHomeClick = {},
        onSecurityHubClick = model.onSecurityHubTabClick,
        securityHubBadged = model.isSecurityHubBadged
      ),
      menu = moneyMovementButtons?.let { buttons ->
        VerticalBarMenu(
          id = "move_money",
          title = "Move money",
          icon = Icon.ArrowsUpDown,
          // The up arrow opens into Send, and the down arrow into Receive.
          splitIcon = "send" to "receive",
          items = buttons.buttons.map { button ->
            val title = button.iconModel.text.orEmpty()
            VerticalBarItem(
              id = title.lowercase(),
              title = title,
              icon = (button.iconModel.iconImage as? IconImage.LocalImage)?.icon ?: Icon.Plus,
              enabled = button.enabled,
              onClick = { button.onClick() }
            )
          }
        )
      },
      trailing = verticalBarSettings(model.trailingToolbarAccessoryModel)
    )
  )
}

/**
 * The hero balance and the money-movement buttons beneath it. The buttons size themselves from
 * the width they're given, so in a pane they're sized from the pane.
 */
@Composable
private fun MoneyHomeBalanceAndButtons(
  model: MoneyHomeBodyModel,
  showButtons: Boolean,
  hasBalanceCoachmark: Boolean,
  onHeroAmountPositioned: (LayoutCoordinates) -> Unit,
  modifier: Modifier = Modifier,
) {
  // Stacks the same way the children did directly inside the LazyColumn item.
  Column(modifier = modifier) {
    MoneyHomeHeroAmount(
      model = model,
      hasBalanceCoachmark = hasBalanceCoachmark,
      onHeroAmountPositioned = onHeroAmountPositioned
    )
    if (showButtons) {
      Spacer(Modifier.height(32.dp))
      MoneyHomeButtons(model = model.buttonsModel)
    }
    Spacer(Modifier.height(40.dp))
  }
}

@Composable
private fun MoneyHomeHeroAmount(
  model: MoneyHomeBodyModel,
  hasBalanceCoachmark: Boolean,
  onHeroAmountPositioned: (LayoutCoordinates) -> Unit,
) {
  Column(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 20.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    with(model.balanceModel) {
      HeroAmount(
        modifier = Modifier
          .clickable(
            interactionSource = MutableInteractionSource(),
            indication = null,
            onClick = {
              model.onHideBalance()
            }
          )
          .thenIf(hasBalanceCoachmark) {
            Modifier.onGloballyPositioned { layoutCoordinates ->
              onHeroAmountPositioned(layoutCoordinates)
            }
          },
        primaryAmount = AnnotatedString(primaryAmount),
        primaryAmountValue = primaryAmountValue,
        primaryAmountAnimationKey = primaryAmountAnimationKey,
        contextLine = secondaryAmount,
        hideBalance = model.hideBalance,
        centerContent = true,
        isLoading = isLoading,
        animateValueChanges = true
      )
    }
  }
}

/**
 * The cards and the animated Getting Started section that follow the balance on Money Home.
 */
private fun LazyListScope.moneyHomeCardItems(
  cardsModel: CardListModel,
  animatedSection: AnimatedSection?,
  horizontalPadding: Dp,
  endBleed: Dp = 0.dp,
  tilesRunToEdges: Boolean = false,
) {
  // Cards
  items(items = cardsModel.cards, key = { it.key }) { cardModel ->
    Card(
      modifier = Modifier.padding(horizontal = horizontalPadding),
      model = cardModel
    )
    Spacer(modifier = Modifier.height(24.dp))
  }

  gettingStartedSectionItem(
    animatedSection = animatedSection,
    horizontalPadding = horizontalPadding,
    endBleed = endBleed,
    tilesRunToEdges = tilesRunToEdges
  )
}

/**
 * The Getting Started section (not a card — its own chrome), animated in/out.
 *
 * @param endBleed how far the list runs past its items' end, such as a pane's outer margin.
 * @param tilesRunToEdges whether the tiles scroll in from the list's edges, through
 * [horizontalPadding] and [endBleed], rather than from the section's.
 */
private fun LazyListScope.gettingStartedSectionItem(
  animatedSection: AnimatedSection?,
  horizontalPadding: Dp,
  endBleed: Dp = 0.dp,
  tilesRunToEdges: Boolean = false,
) {
  val runsToEdge = tilesRunToEdges
  animatedSection?.let { (section, visible) ->
    item(key = "getting-started-section") {
      AnimatedVisibility(
        // Its animation clips to its bounds, so they run to the edge too.
        modifier = Modifier.extendEnd(endBleed),
        visible = visible,
        enter = fadeIn(animationSpec = tween(SECTION_ANIM_DURATION_MS)) +
          expandVertically(animationSpec = tween(SECTION_ANIM_DURATION_MS)),
        exit = fadeOut(animationSpec = tween(SECTION_ANIM_DURATION_MS)) +
          shrinkVertically(animationSpec = tween(SECTION_ANIM_DURATION_MS))
      ) {
        Column {
          GettingStartedSection(
            modifier = Modifier.padding(horizontal = if (runsToEdge) 0.dp else horizontalPadding),
            model = section,
            startBleed = if (runsToEdge) horizontalPadding else 0.dp,
            endBleed = if (runsToEdge) horizontalPadding + endBleed else 0.dp,
            // The tiles reach the side status bar there, so they look like they scroll under it.
            shadesEnd = runsToEdge && LocalHasSideStatusBar.current
          )
          Spacer(modifier = Modifier.height(24.dp))
        }
      }
    }
  }
}

/**
 * Carries how far into recent activity you've scrolled when the window switches between the
 * compact list and the expanded layout's activity pane, as when folding or unfolding the iPhone
 * Duo. Both lists end the same way, with activity and then the tab bar spacer, so a position there
 * maps across by counting from the end. Above activity the lists differ, so the other list keeps
 * its own position, unless that's in activity you've since scrolled away from.
 */
@Composable
private fun CarryActivityScrollAcrossLayouts(
  isExpanded: Boolean,
  compactListState: LazyListState,
  activityListState: LazyListState,
  enabled: Boolean,
) {
  val shownLayout = remember { ShownLayout() }
  LaunchedEffect(isExpanded) {
    val wasExpanded = shownLayout.isExpanded
    shownLayout.isExpanded = isExpanded
    if (!enabled || wasExpanded == null || wasExpanded == isExpanded) return@LaunchedEffect

    val (from, to) = if (isExpanded) {
      compactListState to activityListState
    } else {
      activityListState to compactListState
    }
    // The list being left keeps its last layout, so its position can still be read.
    val fromItemsFromEnd = from.layoutInfo.totalItemsCount - from.firstVisibleItemIndex
    val toItemCount = snapshotFlow { to.layoutInfo.totalItemsCount }.first { it > 0 }
    val toItemsFromEnd = toItemCount - to.firstVisibleItemIndex
    when {
      fromItemsFromEnd in 1..ACTIVITY_TRAILING_ITEM_COUNT ->
        to.scrollToItem(
          index = toItemCount - fromItemsFromEnd,
          scrollOffset = from.firstVisibleItemScrollOffset
        )
      toItemsFromEnd in 1..ACTIVITY_TRAILING_ITEM_COUNT -> to.scrollToItem(0)
    }
  }
}

/** Which layout [CarryActivityScrollAcrossLayouts] last saw, or null before the first. */
private class ShownLayout {
  var isExpanded: Boolean? = null
}

/** The items both Money Home lists end with: recent activity, then the tab bar spacer. */
private const val ACTIVITY_TRAILING_ITEM_COUNT = 2

/**
 * How far this layout's end edge is from [endInRoot], such as a pane's outer margin. Zero until
 * it's been placed.
 */
@Suppress("ContentEmitterReturningValues")
@Composable
private fun rememberEndBleedTo(endInRoot: Float): Dp {
  val density = LocalDensity.current
  var ownEndInRoot by remember { mutableFloatStateOf(0f) }
  Box(
    modifier = Modifier
      .fillMaxSize()
      .onGloballyPositioned { coordinates ->
        ownEndInRoot = coordinates.positionInRoot().x + coordinates.size.width
      }
  )
  return with(density) { (endInRoot - ownEndInRoot).coerceAtLeast(0f).toDp() }
}

/**
 * Measures and places the content [extra] wider than its slot, past the end edge.
 */
private fun Modifier.extendEnd(extra: Dp): Modifier =
  layout { measurable, constraints ->
    val extraPx = extra.roundToPx()
    val placeable = measurable.measure(
      constraints.copy(
        minWidth = constraints.minWidth + extraPx,
        maxWidth = constraints.maxWidth + extraPx
      )
    )
    layout(constraints.maxWidth, placeable.height) {
      placeable.place(0, 0)
    }
  }

/**
 * The floating Money Home / Security Hub tab bar, with Money Home selected.
 */
@Composable
private fun MoneyHomeTabBar(
  model: MoneyHomeBodyModel,
  modifier: Modifier = Modifier,
) {
  val tabs = persistentListOf(
    HomeTab.MoneyHome(
      selected = true,
      onSelected = {}
    ),
    HomeTab.SecurityHub(
      selected = false,
      onSelected = model.onSecurityHubTabClick,
      badged = model.isSecurityHubBadged
    )
  )
  val selectedIndex = tabs.indexOfFirst { it.selected }.let {
      index ->
    if (index == -1) 0 else index
  }

  TabBar(
    modifier = modifier,
    selectedIndex = selectedIndex,
    tabCount = tabs.size
  ) {
    MoneyHomeTabs(
      tabs = tabs
    )
  }
}

@Composable
private fun MoneyHomeHeader() {
  // Reserve space for the fixed top toolbar.
  Spacer(Modifier.height(moneyHomeToolbarReservedHeight() + MONEY_HOME_CONTENT_TOP_PADDING))
}

@Composable
private fun BoxScope.MoneyHomeOverlayToolbar(
  trailingToolbarAccessoryModel: ToolbarAccessoryModel,
  capContentWidth: Boolean = false,
  showsTrailingAccessory: Boolean = true,
) {
  MoneyHomeCollapsibleToolbar(
    trailingAccessory = trailingToolbarAccessoryModel.withCircleBackground()
      .takeIf { showsTrailingAccessory },
    capContentWidth = capContentWidth
  )
}

@Composable
private fun RowScope.MoneyHomeTabs(tabs: ImmutableList<HomeTab>) {
  tabs.forEachIndexed { index, tab ->
    Box(
      modifier = Modifier.weight(1f),
      contentAlignment = Alignment.Center
    ) {
      Tab(
        selected = tab.selected,
        onClick = tab.onSelected,
        icon = tab.icon,
        badged = tab.badged,
        contentDescription = tab.label,
        modifier = Modifier.offset(x = if (index == 0) 3.dp else (-3).dp)
      )
    }
  }
}

/**
 * The Money Home toolbar, overlaid on the top of the screen. Its background always spans the full
 * width. When [capContentWidth] is set (expanded windows), the title and accessory line up with
 * the two panes below instead of the window edges.
 */
@Composable
private fun BoxScope.MoneyHomeCollapsibleToolbar(
  trailingAccessory: ToolbarAccessoryModel?,
  capContentWidth: Boolean = false,
) {
  val topPadding = collapsibleToolbarTopPadding()
  val contentHorizontalPadding =
    if (capContentWidth) AdaptiveLayout.OuterPadding else MONEY_HOME_HORIZONTAL_PADDING
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .height(
        topPadding +
          MONEY_HOME_TOOLBAR_HEIGHT +
          MONEY_HOME_TOOLBAR_BOTTOM_PADDING +
          MONEY_HOME_TOOLBAR_BOTTOM_GRADIENT_HEIGHT
      )
      .align(Alignment.TopCenter)
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(topPadding + MONEY_HOME_TOOLBAR_HEIGHT + MONEY_HOME_TOOLBAR_BOTTOM_PADDING)
        .background(WalletTheme.colors.background)
    ) {
      Box(
        modifier = Modifier
          .thenIf(capContentWidth) {
            Modifier
              .fillMaxWidth()
              .wrapContentWidth(Alignment.CenterHorizontally)
              .widthIn(max = AdaptiveLayout.TwoPaneMaxWidth)
          }
          .padding(
            top = topPadding,
            start = contentHorizontalPadding,
            end = contentHorizontalPadding
          )
          .fillMaxWidth()
          .height(MONEY_HOME_TOOLBAR_HEIGHT)
      ) {
        Toolbar(
          leadingContent = {
            MoneyHomeLeadingHeader()
          },
          trailingContent = {
            trailingAccessory?.let { ToolbarAccessory(model = it) }
          },
          showDesignSystemChrome = false
        )
      }
    }

    Box(
      modifier = Modifier
        .fillMaxWidth()
        .height(MONEY_HOME_TOOLBAR_BOTTOM_GRADIENT_HEIGHT)
        .align(Alignment.BottomCenter)
        .background(
          brush =
            Brush.verticalGradient(
              colors =
                listOf(
                  WalletTheme.colors.background,
                  WalletTheme.colors.background.copy(alpha = 0.65f),
                  Color.Transparent
                )
            )
        )
    )
  }
}

@Composable
fun LiteMoneyHomeScreen(
  modifier: Modifier = Modifier,
  model: LiteMoneyHomeBodyModel,
) {
  val listState = rememberLazyListState()
  BoxWithConstraints(modifier = modifier) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      LiteMoneyHomeScreenTwoPane(model = model)
    } else {
      LiteMoneyHomeContent(
        model = model,
        listState = listState,
        listModifier = Modifier.fillMaxSize()
      )
    }
  }
}

/**
 * Lite Money Home on an expanded window, laid out like other two-pane screens. The toolbar keeps
 * the title and settings in its outer corners, as on Money Home. The first card, the wallets
 * you're protecting, leads the left pane; the rest of the cards sit at the top of the right pane
 * with the Set up button pinned to its bottom.
 */
@Composable
private fun LiteMoneyHomeScreenTwoPane(model: LiteMoneyHomeBodyModel) {
  val singleButton = model.buttonsModel as? MoneyHomeButtonsModel.SingleButtonModel
  val leadCard = model.cardsModel.cards.firstOrNull()
  val otherCards = model.cardsModel.cards.drop(1)
  val contentTopPadding = moneyHomeToolbarReservedHeight() + MONEY_HOME_CONTENT_TOP_PADDING
  Box(
    modifier = Modifier
      .fillMaxSize()
      .background(WalletTheme.colors.background)
  ) {
    TwoPaneRow(
      start = {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = contentTopPadding, bottom = AdaptiveLayout.FooterBottomPadding)
        ) {
          leadCard?.let { Card(model = it) }
        }
      },
      end = {
        TwoPaneContentWithFooter(
          background = WalletTheme.colors.background,
          contentTopPadding = contentTopPadding,
          verticalArrangement = Arrangement.spacedBy(24.dp),
          footer = singleButton?.let { { Button(modifier = Modifier.fillMaxWidth(), model = it.button) } }
        ) {
          otherCards.forEach { cardModel ->
            key(cardModel.key) { Card(model = cardModel) }
          }
          if (singleButton == null) {
            MoneyHomeButtons(model = model.buttonsModel)
          }
        }
      }
    )

    MoneyHomeOverlayToolbar(
      trailingToolbarAccessoryModel = model.trailingToolbarAccessoryModel,
      capContentWidth = true
    )
  }
}

/** The Lite Money Home content: header, cards and buttons in one column. */
@Composable
private fun LiteMoneyHomeContent(
  model: LiteMoneyHomeBodyModel,
  listState: LazyListState,
  modifier: Modifier = Modifier,
  listModifier: Modifier = Modifier.fillMaxSize(),
) {
  Column(
    modifier = modifier
      .background(WalletTheme.colors.background)
  ) {
    Box {
      LazyColumn(
        modifier = listModifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        state = listState
      ) {
        // Header
        item {
          Row(
            modifier = Modifier.padding(horizontal = 20.dp),
            verticalAlignment = Alignment.Top
          ) {
            MoneyHomeLeadingHeader()
            Spacer(Modifier.weight(1F))
            ToolbarAccessory(
              model = model.trailingToolbarAccessoryModel.withCircleBackground()
            )
          }
        }

        // Cards
        items(items = model.cardsModel.cards, key = { it.key }) { cardModel ->
          Spacer(Modifier.height(40.dp))
          Card(
            modifier = Modifier.padding(horizontal = 20.dp),
            model = cardModel
          )
        }

        item {
          MoneyHomeButtons(model = model.buttonsModel)
        }
      }
    }
  }
}

private val MONEY_HOME_HORIZONTAL_PADDING = 20.dp
private val MONEY_HOME_TOOLBAR_HEIGHT = 48.dp
private val MONEY_HOME_TOOLBAR_BOTTOM_PADDING = 8.dp
private val MONEY_HOME_TOOLBAR_BOTTOM_GRADIENT_HEIGHT = 20.dp

@Composable
private fun moneyHomeToolbarReservedHeight() =
  collapsibleToolbarTopPadding() + MONEY_HOME_TOOLBAR_HEIGHT + MONEY_HOME_TOOLBAR_BOTTOM_PADDING

private val MONEY_HOME_CONTENT_TOP_PADDING = 24.dp

@Composable
@NonRestartableComposable
private fun MoneyHomeLeadingHeader() {
  Label(text = "Wallet", type = LabelType.Title2)
}

/**
 * Snapshot of the Getting Started section and its visibility state. When the section transitions
 * to `null`, the last non-null model is retained with `visible = false` long enough to play the
 * shrink + fade-out animation before being cleared.
 */
private data class AnimatedSection(
  val model: GettingStartedSectionModel,
  val visible: Boolean,
)

private const val SECTION_ANIM_DURATION_MS = 300

/**
 * Tracks the Getting Started section so it can animate in when it appears and animate out
 * (shrink + fade) when it goes away.
 */
@Composable
private fun rememberAnimatedSection(
  section: GettingStartedSectionModel?,
): AnimatedSection? {
  var entry by remember { mutableStateOf<AnimatedSection?>(null) }

  LaunchedEffect(section) {
    entry = when {
      section != null -> AnimatedSection(model = section, visible = true)
      entry != null -> entry?.copy(visible = false)
      else -> null
    }
  }

  // Purge after the exit animation has had time to play.
  val isExiting = entry?.visible == false
  LaunchedEffect(isExiting) {
    if (isExiting) {
      delay(SECTION_ANIM_DURATION_MS.milliseconds)
      entry = null
    }
  }

  return entry
}

private fun ToolbarAccessoryModel.withCircleBackground(): ToolbarAccessoryModel {
  return when (this) {
    is ToolbarAccessoryModel.ButtonAccessory -> this
    is ToolbarAccessoryModel.IconAccessory -> copy(
      model = model.copy(
        iconModel = model.iconModel.copy(
          iconBackgroundType = IconBackgroundType.Circle(
            circleSize = IconSize.Regular,
            color = IconBackgroundType.Circle.CircleColor.SubtleBackground
          )
        )
      )
    )
  }
}

@Composable
private fun MoneyHomeButtons(model: MoneyHomeButtonsModel) {
  when (model) {
    is MoneyHomeButtonsModel.MoneyMovementButtonsModel -> {
      BoxWithConstraints(
        Modifier
          .fillMaxWidth()
          .padding(top = 16.dp)
      ) {
        // Divide the width of the screen into chunks for each button. Size chunks for the full
        // row of four, even when Buy or Sell is hidden, so fewer buttons keep the same size and
        // spacing and sit centered rather than spreading across the screen.
        val chunkedWidth = maxWidth / maxOf(model.buttons.size, FULL_MONEY_MOVEMENT_BUTTON_COUNT)
        // Use 1/12th of the space in each chunk for padding on either side of the buttons
        val interButtonSpacing = chunkedWidth / 12
        // Button size is equal to the width of the chunk minus the padding on each side
        val buttonSize = chunkedWidth - (interButtonSpacing * 2)
        val buttons = if (buttonSize >= 80.dp) {
          model.buttons.map { it.withCircleSize(IconSize.Custom(80)) }
        } else {
          model.buttons
        }
        RowOfButtons(
          modifier = Modifier.fillMaxWidth(),
          buttonContents = ButtonContentsList(
            buttonContents = buttons.map {
              {
                IconButton(
                  modifier = Modifier.size(buttonSize),
                  model = it
                )
              }
            }
          ),
          interButtonSpacing = interButtonSpacing
        )
      }
    }

    is MoneyHomeButtonsModel.SingleButtonModel ->
      Button(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(top = 40.dp)
            .padding(horizontal = 20.dp),
        model = model.button
      )
  }
}

/** Buy, Sell, Send and Receive. */
private const val FULL_MONEY_MOVEMENT_BUTTON_COUNT = 4

private fun IconButtonModel.withCircleSize(circleSize: IconSize): IconButtonModel {
  val backgroundType = iconModel.iconBackgroundType
  return if (backgroundType is IconBackgroundType.Circle) {
    copy(
      iconModel = iconModel.copy(
        iconBackgroundType = backgroundType.copy(circleSize = circleSize)
      )
    )
  } else {
    this
  }
}

@Composable
private fun Transactions(
  model: ListModel,
  seeAllButtonModel: ButtonModel?,
  hideValue: Boolean,
  horizontalPadding: Dp = 20.dp,
) {
  Column(
    modifier =
      Modifier
        .padding(horizontal = horizontalPadding)
  ) {
    TransactionList(
      modifier =
        Modifier
          .fillMaxWidth(),
      model = model,
      hideValue = hideValue
    )
    seeAllButtonModel?.let {
      Button(model = seeAllButtonModel)
    }
  }
}
