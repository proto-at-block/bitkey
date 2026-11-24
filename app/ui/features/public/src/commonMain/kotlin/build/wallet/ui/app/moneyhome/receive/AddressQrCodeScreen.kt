package build.wallet.ui.app.moneyhome.receive

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import build.wallet.partnerships.PartnerInfo
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.Icon.LargeIconWarningFilled
import build.wallet.statemachine.core.LabelModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.qr.QrCodeState
import build.wallet.statemachine.receive.AddressQrCodeBodyModel
import build.wallet.statemachine.receive.AddressQrCodeBodyModel.Content.Error
import build.wallet.statemachine.receive.AddressQrCodeBodyModel.Content.QrCode
import build.wallet.ui.app.ToolbarButtonsShownInVerticalBar
import build.wallet.ui.app.VerticalBarItem
import build.wallet.ui.app.VerticalBarMenu
import build.wallet.ui.app.VerticalBarModel
import build.wallet.ui.app.showInVerticalBar
import build.wallet.ui.app.withToolbarButtons
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.button.buttonStyle
import build.wallet.ui.components.card.CardContainer
import build.wallet.ui.components.header.Header
import build.wallet.ui.components.icon.IconImage
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.label.labelStyle
import build.wallet.ui.app.core.form.FormScreenLargeTitleBlock
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.Divider
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.TwoPaneContentWithFooter
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClassFor
import build.wallet.ui.compose.getScreenSize
import build.wallet.ui.components.qr.QrCode
import build.wallet.ui.components.qr.QrCodeLoader
import build.wallet.ui.components.toolbar.Toolbar
import build.wallet.ui.model.toolbar.inlineTitle
import build.wallet.ui.model.toolbar.ToolbarModel
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.icon.IconImage
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.system.BackHandler
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.delay

private val QrCodeCardMaxWidth = 360.dp

@Composable
fun AddressQrCodeScreen(
  modifier: Modifier = Modifier,
  model: AddressQrCodeBodyModel,
) {
  BackHandler(onBack = model.onBack)
  // Sized from the screen, as Security Hub is, rather than with BoxWithConstraints, which would
  // subcompose the whole screen.
  Box(
    modifier =
      modifier
        .background(WalletTheme.colors.background)
  ) {
    val useUnfoldedLayout = layoutWidthClassFor(getScreenSize().width) == LayoutWidthClass.Expanded
    // Unfolded, the title moves out of the toolbar to the top of the left pane, as on forms.
    val unfoldedTitle = model.toolbarModel.inlineTitle?.title
      ?.takeIf { useUnfoldedLayout && model.content is QrCode }
    // Beside a side status bar, folded or unfolded, share and the partners move into the system's
    // vertical bar with the toolbar's buttons. Shown from above the folded/unfolded branch, so the
    // bar keeps one owner while folding and unfolding.
    val actionsInVerticalBar = (model.content as? QrCode)
      ?.let { showInVerticalBar(receiveVerticalBarModel(model.toolbarModel, it)) } == true
    Column(modifier = Modifier.fillMaxSize()) {
      if (useUnfoldedLayout) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .wrapContentWidth(Alignment.CenterHorizontally)
            .widthIn(max = AdaptiveLayout.TwoPaneMaxWidth)
            .padding(horizontal = AdaptiveLayout.OuterPadding)
        ) {
          ReceiveToolbar(
            model = if (unfoldedTitle != null) model.toolbarModel.copy(title = null) else model.toolbarModel,
            buttonsInVerticalBar = actionsInVerticalBar
          )
        }
      } else {
        Box(modifier = Modifier.padding(horizontal = 20.dp)) {
          ReceiveToolbar(model = model.toolbarModel, buttonsInVerticalBar = actionsInVerticalBar)
        }
      }
      val unfoldedContent = model.content as? QrCode
      if (useUnfoldedLayout && unfoldedContent != null) {
        UnfoldedQrCodeContent(
          modifier = Modifier
            .fillMaxWidth()
            .weight(1f),
          title = unfoldedTitle,
          content = unfoldedContent,
          showActions = !actionsInVerticalBar
        )
      } else {
        Box(
          modifier =
            Modifier
              .fillMaxWidth()
              .weight(1f)
        ) {
          val scrollState = rememberScrollState()

          Box(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier.fillMaxSize()
          ) {
            Column(
              modifier = Modifier
                .verticalScroll(scrollState)
                .fillMaxSize(),
              horizontalAlignment = Alignment.CenterHorizontally
            ) {
              when (val content = model.content) {
                is QrCode ->
                  FoldedQrCodeContent(
                    content = content,
                    qrCodeMaxWidth = QrCodeCardMaxWidth
                  )

                is Error ->
                  Box(modifier = Modifier.padding(horizontal = 20.dp)) {
                    Header(
                      model =
                        FormHeaderModel(
                          headline = content.title,
                          subline = content.subline,
                          icon = LargeIconWarningFilled,
                          alignment = FormHeaderModel.Alignment.CENTER
                        )
                    )
                  }
              }
            }
          }

          // Gradient overlay at top of scroll area — fades in as user scrolls
          val isScrolled by remember(scrollState) { derivedStateOf { scrollState.value > 0 } }
          if (isScrolled) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .height(20.dp)
                .align(Alignment.TopCenter)
                .graphicsLayer { alpha = (scrollState.value / 40f).coerceIn(0f, 1f) }
                .background(
                  brush = Brush.verticalGradient(
                    colors = listOf(
                      WalletTheme.colors.background,
                      WalletTheme.colors.background.copy(alpha = 0.65f),
                      Color.Transparent
                    )
                  )
                )
            )
          }
        }

        // Sticky bottom action buttons
        when (val content = model.content) {
          is QrCode -> if (actionsInVerticalBar) {
            // Leaves the scrolling content clear of the bottom edge.
            Spacer(Modifier.height(16.dp))
          } else {
            CircularActionButtons(
              modifier = Modifier
                .padding(horizontal = 20.dp)
                .padding(vertical = 16.dp),
              partners = content.partners,
              onPartnerClick = content.onPartnerClick,
              onShareClick = content.onShareClick,
              loadingPartnerId = content.loadingPartnerId
            )
          }
          is Error -> Unit
        }
      }
    }
  }
}

@Composable
private fun FoldedQrCodeContent(
  content: QrCode,
  qrCodeMaxWidth: Dp,
) {
  var isAddressExpanded by remember(content.addressDisplayString) {
    mutableStateOf(false)
  }
  val copied = content.copyButtonIcon == Icon.SmallIconCheckFilled

  Column(
    modifier = Modifier.fillMaxWidth(),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 32.dp),
      contentAlignment = Alignment.Center
    ) {
      QrCodeWithAddressCard(
        onCopyClick = content.onCopyClick,
        qrCodeState = content.qrCodeState,
        maxWidth = qrCodeMaxWidth
      )
    }

    if (content.hideAddressByDefault) {
      ExpandableAddressSection(
        modifier = Modifier.padding(horizontal = 32.dp),
        expanded = isAddressExpanded,
        onToggle = { isAddressExpanded = !isAddressExpanded },
        onCopyClick = content.onCopyClick,
        copied = copied,
        address = content.addressDisplayString,
        isLoadingPlaceholder = content.isAddressLoadingPlaceholder,
        isRefreshing = content.isRefreshing,
        onVerifyClick = content.onVerifyClick
      )
    } else {
      StaticAddressSection(
        modifier = Modifier.padding(horizontal = 32.dp),
        onCopyClick = content.onCopyClick,
        copied = copied,
        address = content.addressDisplayString,
        isLoadingPlaceholder = content.isAddressLoadingPlaceholder,
        isRefreshing = content.isRefreshing,
        onVerifyClick = content.onVerifyClick
      )
    }

    ReceiveWarningLabel(
      modifier = Modifier
        .padding(horizontal = 32.dp)
        .padding(top = 8.dp)
    )
  }
}

/**
 * The toolbar, which leaves out its buttons when [buttonsInVerticalBar] says the screen already
 * put them in the system's vertical bar with its own actions.
 */
@Composable
private fun ReceiveToolbar(
  model: ToolbarModel,
  buttonsInVerticalBar: Boolean,
) {
  if (buttonsInVerticalBar) {
    ToolbarButtonsShownInVerticalBar { Toolbar(model = model) }
  } else {
    Toolbar(model = model)
  }
}

/**
 * The vertical bar's controls: the toolbar's close and refresh at the top, and share and a menu of
 * the transfer partners at the bottom. The menu stays one button however many partners there are,
 * showing a stack of their logos.
 */
private fun receiveVerticalBarModel(
  toolbar: ToolbarModel,
  content: QrCode,
): VerticalBarModel =
  VerticalBarModel(
    actions = listOf(
      VerticalBarItem(
        id = "receive_share",
        title = "Share",
        // As on the share button in the content.
        icon = Icon.FileUpload,
        onClick = content.onShareClick
      )
    ),
    menu = content.partners.takeIf { it.isNotEmpty() }?.let { partners ->
      VerticalBarMenu(
        id = "receive_partners",
        title = "Transfer from",
        // Until the logos load, and for partners without one.
        icon = Icon.Bitcoin,
        prominent = false,
        // The menu's button shows up to three of the partners' own logos, the first alphabetically
        // large and in front.
        imageUrls = partners.sortedBy { it.name.lowercase() }.mapNotNull { it.logoUrl },
        items = partners.map { partner ->
          VerticalBarItem(
            id = "receive_partner_${partner.partnerId.value}",
            title = partner.name,
            icon = Icon.Bitcoin,
            imageUrl = partner.logoUrl,
            // The content shows a spinner on the partner that's loading; the menu can't, so it
            // holds off another pick until the first one opens.
            enabled = content.loadingPartnerId == null,
            onClick = { content.onPartnerClick(partner) }
          )
        }
      )
    }
  ).withToolbarButtons(toolbar)

/**
 * Unfolded Receive: the title above a QR code as large as the left pane allows, and on the right,
 * the address and warning along the bottom, level with the bottom of the QR code, where they're in
 * reach. The address expands upwards from there. Without a vertical bar, the share and partner
 * buttons sit above the address when [showActions].
 */
@Composable
private fun UnfoldedQrCodeContent(
  title: String?,
  content: QrCode,
  showActions: Boolean,
  modifier: Modifier = Modifier,
) {
  var isAddressExpanded by remember(content.addressDisplayString) {
    mutableStateOf(false)
  }
  val copied = content.copyButtonIcon == Icon.SmallIconCheckFilled
  // Space below the QR code in the left pane, in pixels. Set as the left pane measures, which
  // [TwoPaneRow] does before the right, so the right pane lines its bottom up in the same pass.
  val belowQrCode = remember { mutableIntStateOf(0) }

  TwoPaneRow(
    modifier = modifier,
    start = {
      TitleAboveQrCode(
        title = title,
        onBelowQrCode = { belowQrCode.intValue = it },
        qrCode = {
          QrCodeWithAddressCard(
            onCopyClick = content.onCopyClick,
            qrCodeState = content.qrCodeState,
            maxWidth = Dp.Unspecified
          )
        }
      )
    }
  ) {
    BoxWithConstraints(
      modifier = Modifier
        .fillMaxSize()
        .bottomPadding { belowQrCode.intValue }
    ) {
      val paneHeight = maxHeight
      // Taller than the pane (a long address, expanded), the column scrolls.
      Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
        Column(
          modifier = Modifier.heightIn(min = paneHeight),
          verticalArrangement = Arrangement.Bottom
        ) {
          if (showActions) {
            CircularActionButtons(
              modifier = Modifier.padding(bottom = 24.dp),
              partners = content.partners,
              onPartnerClick = content.onPartnerClick,
              onShareClick = content.onShareClick,
              loadingPartnerId = content.loadingPartnerId
            )
          }
          if (content.hideAddressByDefault) {
            ExpandableAddressSection(
              expanded = isAddressExpanded,
              onToggle = { isAddressExpanded = !isAddressExpanded },
              onCopyClick = content.onCopyClick,
              copied = copied,
              address = content.addressDisplayString,
              isLoadingPlaceholder = content.isAddressLoadingPlaceholder,
              isRefreshing = content.isRefreshing,
              onVerifyClick = content.onVerifyClick
            )
          } else {
            StaticAddressSection(
              onCopyClick = content.onCopyClick,
              copied = copied,
              address = content.addressDisplayString,
              isLoadingPlaceholder = content.isAddressLoadingPlaceholder,
              isRefreshing = content.isRefreshing,
              onVerifyClick = content.onVerifyClick
            )
          }

          ReceiveWarningLabel(modifier = Modifier.padding(top = 8.dp))
        }
      }
    }
  }
}

/**
 * [title] at the top, and beneath it, a square [qrCode] as large as the space left allows, keeping
 * [AdaptiveLayout.FooterBottomPadding] below it. Reports the space left below it to [onBelowQrCode].
 */
@Composable
private fun TitleAboveQrCode(
  title: String?,
  onBelowQrCode: (Int) -> Unit,
  qrCode: @Composable () -> Unit,
) {
  Layout(
    modifier = Modifier.fillMaxSize(),
    content = {
      Box {
        // Title1, like the headlines on the other two-pane screens.
        title?.let { FormScreenLargeTitleBlock(eyebrow = null, title = it, titleType = LabelType.Title1) }
      }
      Box { qrCode() }
    }
  ) { measurables, constraints ->
    val width = constraints.maxWidth
    val titlePlaceable = measurables[0].measure(constraints.copy(minWidth = 0, minHeight = 0))
    val qrCodeTop = titlePlaceable.height + if (title != null) TitleToQrCodeSpacing.roundToPx() else 0
    val side = minOf(
      width,
      constraints.maxHeight - qrCodeTop - AdaptiveLayout.FooterBottomPadding.roundToPx()
    ).coerceAtLeast(UnfoldedQrCodeMinSize.roundToPx())
    val qrCodePlaceable = measurables[1].measure(Constraints.fixed(side, side))
    val height = constraints.maxHeight
    onBelowQrCode((height - qrCodeTop - side).coerceAtLeast(0))
    layout(width, height) {
      titlePlaceable.placeRelative(0, 0)
      qrCodePlaceable.placeRelative(0, qrCodeTop)
    }
  }
}

/** Pads the bottom by [px], read as this measures, so it can follow another pane's layout. */
private fun Modifier.bottomPadding(px: () -> Int) =
  layout { measurable, constraints ->
    val bottom = px().coerceIn(0, constraints.maxHeight)
    val placeable = measurable.measure(constraints.offset(vertical = -bottom))
    layout(placeable.width, placeable.height + bottom) {
      placeable.placeRelative(0, 0)
    }
  }

private val TitleToQrCodeSpacing = 24.dp

/** Smallest the unfolded QR code gets, on a window too short to fit it beneath the title. */
private val UnfoldedQrCodeMinSize = 200.dp

@Composable
private fun ReceiveWarningLabel(modifier: Modifier = Modifier) {
  Box(modifier = modifier) {
    Label(
      model = LabelModel.StringModel(
        "This address only accepts Bitcoin (BTC). " +
          "Sending other assets will result in permanent loss of funds."
      ),
      type = LabelType.Body4Mono,
      alignment = TextAlign.Start,
      treatment = LabelTreatment.Secondary,
      style = WalletTheme.labelStyle(LabelType.Body4Mono, LabelTreatment.Secondary, TextAlign.Start)
        .copy(fontSize = 10.sp)
    )
  }
}

@Composable
private fun QrCodeWithAddressCard(
  modifier: Modifier = Modifier,
  onCopyClick: () -> Unit = {},
  qrCodeState: QrCodeState,
  maxWidth: Dp,
) {
  val cardBackgroundColor = WalletTheme.colors.subtleBackground
  val interactionSource = remember { MutableInteractionSource() }

  CardContainer(
    // Apply the cap before filling so the card fills only up to [maxWidth].
    modifier = modifier
      .widthIn(max = maxWidth)
      .fillMaxWidth()
      .clickable(
        interactionSource = interactionSource,
        indication = null,
        onClick = { onCopyClick() }
      ),
    backgroundColor = cardBackgroundColor,
    cornerRadius = 12.dp,
    borderWidth = 0.dp,
    paddingValues = PaddingValues(horizontal = 24.dp, vertical = 24.dp)
  ) {
    Box(
      modifier = Modifier.fillMaxWidth().aspectRatio(1f),
      contentAlignment = Alignment.Center
    ) {
      when (qrCodeState) {
        is QrCodeState.Loading -> {
          QrCodeLoader(
            modifier = Modifier.fillMaxWidth()
          )
        }
        is QrCodeState.Success -> {
          QrCode(
            matrix = qrCodeState.matrix,
            centerIcon = Icon.BitcoinStroked,
            backgroundColor = cardBackgroundColor
          )
        }
        is QrCodeState.Error -> {
          QrCodeError(
            modifier = Modifier.fillMaxWidth()
          )
        }
      }
    }
  }
}

@Composable
private fun QrCodeError(modifier: Modifier = Modifier) {
  Column(
    modifier = modifier
      .clip(RoundedCornerShape(8.dp))
      .background(WalletTheme.colors.secondary)
      .padding(36.dp)
      .fillMaxSize(),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center
  ) {
    IconImage(
      model = IconModel(
        iconImage = IconImage.LocalImage(Icon.SmallIconWarning),
        iconSize = IconSize.Small
      )
    )
    Label(
      modifier = Modifier.padding(top = 8.dp),
      type = LabelType.Body3Bold,
      text = "QR code unavailable",
      alignment = TextAlign.Center
    )
    Label(
      modifier = Modifier.padding(top = 2.dp),
      text = "Use the address below to deposit bitcoin to your Bitkey wallet.",
      type = LabelType.Body4Medium,
      treatment = LabelTreatment.Secondary,
      alignment = TextAlign.Center
    )
  }
}

@Composable
private fun AddressLabel(
  modifier: Modifier = Modifier,
  address: LabelModel,
  isLoadingPlaceholder: Boolean = false,
  isRefreshing: Boolean = false,
  textAlign: TextAlign = TextAlign.Center,
) {
  // Track animation state
  var displayedAddress by remember { mutableStateOf(address) }
  var isAnimating by remember { mutableStateOf(false) }

  // Character pool for randomization (valid Bitcoin address characters)
  val charPool = remember { ('a'..'z') + ('A'..'Z') + ('0'..'9') }

  // Update displayed address when address changes (but not during animation)
  LaunchedEffect(address, isAnimating) {
    if (!isAnimating) {
      displayedAddress = address
    }
  }

  // Run animation while isRefreshing is true
  LaunchedEffect(isRefreshing, address) {
    if (isRefreshing) {
      isAnimating = true

      // Get the address string to randomize
      val addressString = when (address) {
        is LabelModel.StringModel -> address.string
        is LabelModel.StringWithStyledSubstringModel -> address.string
        is LabelModel.ChunkedAddressModel -> address.string
        else -> {
          isAnimating = false
          return@LaunchedEffect
        }
      }

      // Skip animation if address is just the loading placeholder.
      if (isLoadingPlaceholder) {
        isAnimating = false
        return@LaunchedEffect
      }

      val frameDelay = 50L // Update every 50ms

      while (isRefreshing) {
        // Randomize each character (preserve spaces)
        val randomized = addressString.map { char ->
          if (char.isWhitespace()) char else charPool.random()
        }.joinToString("")

        displayedAddress = when (address) {
          is LabelModel.StringModel -> address.copy(string = randomized)
          is LabelModel.StringWithStyledSubstringModel ->
            address.copy(string = randomized)
          is LabelModel.ChunkedAddressModel -> address.copy(string = randomized)
          else -> address
        }

        delay(frameDelay)
      }

      // Animation complete - restore actual address
      displayedAddress = address
      isAnimating = false
    } else {
      // When not refreshing, ensure we show the actual address
      displayedAddress = address
      isAnimating = false
    }
  }

  Label(
    modifier = modifier,
    model = displayedAddress,
    type = if (isLoadingPlaceholder) LabelType.Body3Mono else LabelType.Body2Mono,
    alignment = textAlign,
    treatment = LabelTreatment.Primary
  )
}

@Composable
private fun AnimatedCopyIcon(
  copied: Boolean,
  onClick: () -> Unit,
) {
  val copyIcon = if (copied) Icon.CheckmarkCircleFill else Icon.Copy

  Box(
    modifier = Modifier.clickable(onClick = onClick),
    contentAlignment = Alignment.Center
  ) {
    val scale = remember { Animatable(1f) }
    var displayedIcon by remember { mutableStateOf(copyIcon) }

    LaunchedEffect(copyIcon) {
      if (displayedIcon != copyIcon) {
        scale.animateTo(
          targetValue = 0f,
          animationSpec = tween(durationMillis = 150)
        )
        displayedIcon = copyIcon
        scale.animateTo(
          targetValue = 1f,
          animationSpec = spring(dampingRatio = 0.5f, stiffness = 300f)
        )
      } else {
        // Snap to full scale if cancelled mid-animation and restarted
        scale.snapTo(1f)
      }
    }

    IconImage(
      model = IconModel(
        icon = displayedIcon,
        iconSize = IconSize.Accessory
      ),
      modifier = Modifier
        .graphicsLayer {
          scaleX = scale.value
          scaleY = scale.value
        },
      color = WalletTheme.colors.foreground60
    )
  }
}

@Composable
private fun AnimatedVerifyButton(onVerifyClick: (() -> Unit)?) {
  AnimatedVisibility(
    visible = onVerifyClick != null,
    enter = fadeIn(spring(stiffness = 400f)) + scaleIn(
      spring(dampingRatio = 0.6f, stiffness = 400f),
      initialScale = 0.8f
    ),
    exit = fadeOut(spring(stiffness = 500f)) + scaleOut(
      spring(stiffness = 500f),
      targetScale = 0.8f
    )
  ) {
    Button(
      text = "Verify",
      leadingIcon = Icon.Bitkey,
      style = WalletTheme.buttonStyle(
        treatment = ButtonModel.Treatment.Secondary,
        size = ButtonModel.Size.Compact
      ).copy(iconSize = IconSize.Custom(16)),
      enabled = onVerifyClick != null,
      onClick = { onVerifyClick?.invoke() }
    )
  }
}

@Composable
private fun ExpandableAddressSection(
  modifier: Modifier = Modifier,
  expanded: Boolean,
  onToggle: () -> Unit,
  onCopyClick: () -> Unit,
  copied: Boolean,
  address: LabelModel,
  isLoadingPlaceholder: Boolean,
  isRefreshing: Boolean,
  onVerifyClick: (() -> Unit)? = null,
) {
  Column(modifier = modifier.fillMaxWidth()) {
    // Header row
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .height(52.dp)
        .clickable(onClick = onToggle)
        .padding(vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      // Left group: chevron + label + copy
      Row(
        modifier = Modifier.weight(1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        val chevronRotation by animateFloatAsState(
          targetValue = if (expanded) 90f else 0f,
          label = "chevron-rotation"
        )
        IconImage(
          model = IconModel(
            icon = Icon.CaretRight,
            iconSize = IconSize.Custom(14)
          ),
          modifier = Modifier.rotate(chevronRotation),
          color = WalletTheme.colors.foreground60
        )
        Label(
          text = "YOUR ADDRESS",
          type = LabelType.Body4Mono,
          treatment = LabelTreatment.Secondary
        )
        AnimatedCopyIcon(copied = copied, onClick = onCopyClick)
      }

      AnimatedVerifyButton(onVerifyClick = onVerifyClick)
    }

    // Expandable address content
    AnimatedVisibility(
      visible = expanded,
      enter = expandVertically(),
      exit = shrinkVertically()
    ) {
      AddressLabel(
        modifier = Modifier
          .clickable(onClick = onCopyClick)
          .padding(bottom = 16.dp),
        address = address,
        isLoadingPlaceholder = isLoadingPlaceholder,
        isRefreshing = isRefreshing,
        textAlign = TextAlign.Start
      )
    }

    Divider()
  }
}

@Composable
private fun StaticAddressSection(
  modifier: Modifier = Modifier,
  onCopyClick: () -> Unit,
  copied: Boolean,
  address: LabelModel,
  isLoadingPlaceholder: Boolean,
  isRefreshing: Boolean,
  onVerifyClick: (() -> Unit)? = null,
) {
  Column(modifier = modifier.fillMaxWidth()) {
    // Header row
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .height(52.dp)
        .padding(vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
      Label(
        text = "YOUR ADDRESS",
        type = LabelType.Body4Mono,
        treatment = LabelTreatment.Secondary
      )
      AnimatedCopyIcon(copied = copied, onClick = onCopyClick)
      Spacer(modifier = Modifier.weight(1f))
      AnimatedVerifyButton(onVerifyClick = onVerifyClick)
    }

    // Address always visible
    AddressLabel(
      modifier = Modifier
        .clickable(onClick = onCopyClick)
        .padding(bottom = 16.dp),
      address = address,
      isLoadingPlaceholder = isLoadingPlaceholder,
      isRefreshing = isRefreshing,
      textAlign = TextAlign.Start
    )

    Divider()
  }
}

@Composable
private fun CircularActionButtons(
  modifier: Modifier = Modifier,
  partners: ImmutableList<PartnerInfo>,
  onPartnerClick: (PartnerInfo) -> Unit,
  onShareClick: () -> Unit,
  loadingPartnerId: String? = null,
) {
  Row(
    modifier = modifier
      .then(
        if (partners.size > 1) {
          Modifier.horizontalScroll(rememberScrollState())
        } else {
          Modifier
        }
      ),
    horizontalArrangement = Arrangement.spacedBy(24.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    ActionButton(
      icon = Icon.Share,
      text = "Share",
      onClick = onShareClick
    )

    partners.forEach { partner ->
      PartnerActionButton(
        logoUrl = partner.logoUrl,
        name = partner.name,
        onClick = { onPartnerClick(partner) },
        isLoading = partner.partnerId.value == loadingPartnerId
      )
    }
  }
}
