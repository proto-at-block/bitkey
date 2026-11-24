package build.wallet.ui.app.coincontrol

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import build.wallet.compose.coroutines.rememberStableCoroutineScope
import build.wallet.ui.app.coincontrol.DotPadlock.drawDotPadlock
import build.wallet.ui.components.label.Label
import build.wallet.ui.model.ComposeModel
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

/**
 * Slide to lock, in place of a switch. Sliding right locks the coin, and sliding left unlocks it.
 * Sliding buzzes harder the further it goes, and can build the dots padlock over the screen;
 * letting go at the end changes the lock, and letting go before it slides back. Without the
 * padlock, the slider says "Locked" or "Unlocked" once the change saves, then "Slide to…" again.
 *
 * @property isLocked whether the coin is locked. While a change is saving, it's the new value.
 * @property isConfirmingUnlock whether the customer is confirming an unlock, so the handle waits
 * at the unlocked end until they decide.
 * @property isEnabled whether the slider can be slid, which it can't while a change saves.
 * @property showsPadlock whether sliding builds the fullscreen dots padlock, which plays the
 * change once it saves.
 * @property onLockedChange called with the new value when the customer slides to the end.
 */
data class CoinLockSliderModel(
  val isLocked: Boolean,
  val isConfirmingUnlock: Boolean,
  val isEnabled: Boolean,
  val showsPadlock: Boolean,
  val onLockedChange: (Boolean) -> Unit,
) : ComposeModel {
  @Composable
  override fun render(modifier: Modifier) {
    CoinLockSlider(model = this, modifier = modifier)
  }
}

/** How far the customer has to slide before letting go changes the lock. */
internal const val COMMIT_PROGRESS = 0.94f

private val THUMB_PADLOCK_SIZE = 30.dp
private val TRACK_HEIGHT = 64.dp
private val THUMB_SIZE = 56.dp
private val THUMB_INSET = 4.dp

/** How long the label's shimmer takes to cross, then rest, before it crosses again. */
private const val SHIMMER_MILLIS = 2600

/** How long the slider says "Locked" or "Unlocked" once a change saves, without the padlock. */
internal const val CONFIRMATION_MILLIS = 1500L

/** How long the slider's label takes to fade from one text to the next. */
private const val LABEL_FADE_MILLIS = 250
private const val SHIMMER_SWEEP = 0.7f

/**
 * What the slider and the fullscreen padlock share: where the handle is, and whether a lock
 * change the slider asked for should play a flourish.
 *
 * @param initialPosition where the handle starts: 0 at the unlocked end, 1 at the locked end.
 */
@Stable
internal class CoinLockGesture(initialPosition: Float) {
  /** Where the handle rests or springs to when the customer isn't sliding it. */
  val settled = Animatable(initialPosition)

  /** Where the customer is holding the handle, or `null` when they aren't. */
  var dragPosition by mutableStateOf<Float?>(null)

  /** Where the handle is: 0 at the unlocked end, 1 at the locked end. */
  val position: Float get() = dragPosition ?: settled.value

  /** Whether the handle is still heading home after the customer let go of it. */
  var isReturning by mutableStateOf(false)

  /**
   * How many times the customer has let go of the handle. Each release sends it home, even when
   * the whole drag fit between two frames, so no composition saw it dragging.
   */
  var releases by mutableIntStateOf(0)

  /**
   * Whether the handle is where it is because of the customer: they're holding it, or it's on its
   * way back from where they let go. A lock change from elsewhere moves it without either.
   */
  val isScrubbing: Boolean get() = dragPosition != null || isReturning

  /** Where the handle heads after a change, until the screen answers it. */
  var pendingTarget by mutableStateOf<Float?>(null)

  /**
   * The model the pending change was asked of. Any newer model has answered it, by showing the
   * change or, if saving failed before it showed, not.
   */
  private var pendingFrom: CoinLockSliderModel? = null

  /** The lock value the slider asked for, so its flourish plays once the screen shows it. */
  var armedFor by mutableStateOf<Boolean?>(null)

  var isFlourishing by mutableStateOf(false)

  /** How visible the handle's padlock is, which fades in as the lock flourish's fades out. */
  var handleLockAlpha by mutableFloatStateOf(1f)
  var sliderTopInRoot by mutableFloatStateOf(Float.NaN)

  /** How far the handle is from [isLocked]'s end toward the other one, from 0 to 1. */
  fun progressToward(isLocked: Boolean): Float = if (isLocked) 1f - position else position

  /** Asks [model] to flip the lock, and heads the handle there until the screen answers. */
  fun requestFlip(model: CoinLockSliderModel) {
    val locking = !model.isLocked
    armedFor = locking
    pendingTarget = if (locking) 1f else 0f
    pendingFrom = model
    model.onLockedChange(locking)
  }

  /**
   * Where the handle belongs for [model]. A change the slider just asked for wins until the screen
   * answers it, so the handle doesn't spring back before the screen shows it.
   */
  fun targetFor(model: CoinLockSliderModel): Float {
    val pending = pendingTarget
    return if (pending == null || isAnswered(model, pending)) model.shownTarget() else pending
  }

  /** Forgets a change [model] has answered, and a flourish that shouldn't play any more. */
  fun settle(model: CoinLockSliderModel) {
    val pending = pendingTarget
    val shown = model.shownTarget()
    if (pending != null && isAnswered(model, pending)) {
      pendingTarget = null
      pendingFrom = null
      // A change that failed before it showed never will, so a later sync doesn't flourish.
      if (pending != shown) armedFor = null
    }
    // An unlock the customer canceled doesn't play its flourish if the coin unlocks some other way.
    if (shown == 1f && pendingTarget == null && armedFor == false) armedFor = null
  }

  /**
   * Forgets the flourish for a change the slider asked for that didn't save, now that the screen
   * shows [isLocked] again, so it doesn't play if the change lands later from elsewhere. A change
   * still waiting on the screen, or on the unlock sheet, keeps its flourish.
   */
  fun disarmUnsaved(
    isLocked: Boolean,
    isConfirmingUnlock: Boolean,
  ) {
    val isWaiting = pendingTarget != null || isConfirmingUnlock
    if (armedFor == !isLocked && !isWaiting) armedFor = null
  }

  private fun isAnswered(
    model: CoinLockSliderModel,
    pending: Float,
  ): Boolean = pending == model.shownTarget() || model !== pendingFrom

  private fun CoinLockSliderModel.shownTarget(): Float =
    if (isLocked && !isConfirmingUnlock) 1f else 0f
}

internal val LocalCoinLockGesture = staticCompositionLocalOf<CoinLockGesture?> { null }

@Composable
fun CoinLockSlider(
  model: CoinLockSliderModel,
  modifier: Modifier = Modifier,
) {
  val gesture = LocalCoinLockGesture.current
    ?: remember { CoinLockGesture(initialPosition = if (model.isLocked) 1f else 0f) }
  val haptics = rememberCoinLockHaptics()
  val colors = WalletTheme.colors
  val density = LocalDensity.current
  SettleHandle(model = model, gesture = gesture)

  val commit = rememberCoinLockCommit(model = model, gesture = gesture)
  val confirmation = rememberCoinLockConfirmation(model = model, gesture = gesture)
  val reduceMotion = rememberCoinLockReduceMotion()
  LaunchedEffect(confirmation) {
    when (confirmation) {
      true -> haptics.locked()
      false -> haptics.unlocked()
      null -> Unit
    }
  }

  BoxWithConstraints(
    modifier = modifier
      .fillMaxWidth()
      .height(TRACK_HEIGHT)
      .onGloballyPositioned { gesture.sliderTopInRoot = it.boundsInRoot().top }
      .clip(CircleShape)
      // The secondary button's color, so the track stands out from the screen in light and dark.
      .background(colors.secondary)
      .coinLockSemantics(model = model, onCommit = commit)
      .coinLockKeys(isEnabled = model.isEnabled, onCommit = commit)
      .testTag("coin-lock-slider")
  ) {
    val travelPx = with(density) { (maxWidth - THUMB_SIZE - THUMB_INSET * 2).toPx() }
      .coerceAtLeast(1f)
    val thumbOffsetPx = with(density) { THUMB_INSET.toPx() } + gesture.position * travelPx
    val thumbRightPx = thumbOffsetPx + with(density) { (THUMB_SIZE + THUMB_INSET).toPx() }

    // The primary button's color, which is the inverse of the screen's in light and dark. Solid,
    // so the label over it always has the contrasting color to switch to.
    Box(
      modifier = Modifier
        .fillMaxHeight()
        .width(with(density) { thumbRightPx.toDp() })
        .clip(CircleShape)
        .background(colors.inverseBackground)
    )

    // A slide that starts while the slider says what changed goes back to "Slide to…".
    val text = when (confirmation.takeIf { gesture.dragPosition == null }) {
      true -> "Locked"
      false -> "Unlocked"
      null -> if (model.isLocked) "Slide to unlock" else "Slide to lock"
    }
    Crossfade(
      targetState = text,
      animationSpec = tween(durationMillis = if (reduceMotion) 0 else LABEL_FADE_MILLIS),
      label = "coin-lock-label",
      modifier = Modifier.align(Alignment.Center)
    ) { shownText ->
      ShimmerLabel(
        text = shownText,
        slidesRight = !model.isLocked,
        fillEdgePx = thumbRightPx,
        progress = gesture.progressToward(model.isLocked)
      )
    }

    SliderThumb(
      model = model,
      gesture = gesture,
      haptics = haptics,
      travelPx = travelPx,
      onCommit = commit,
      modifier = Modifier
        .align(Alignment.CenterStart)
        .offset { IntOffset(thumbOffsetPx.roundToInt(), 0) }
    )
  }
}

/**
 * Flips the lock for the newest [model], however long ago the slider, keys or screen reader took
 * hold of it. A reference to a local function that reads [model] would keep the first model: the
 * Compose compiler remembers such a reference without what it captures, so every slide after the
 * first would ask for the same change again.
 */
@Composable
internal fun rememberCoinLockCommit(
  model: CoinLockSliderModel,
  gesture: CoinLockGesture,
): () -> Unit {
  val currentModel by rememberUpdatedState(model)
  return remember(gesture) { { gesture.requestFlip(currentModel) } }
}

/**
 * What a change the slider asked for did, once it saves, for the slider to say without the
 * padlock: `true` for "Locked", `false` for "Unlocked", or `null` for its usual "Slide to…". It
 * says so for [CONFIRMATION_MILLIS]. A change from elsewhere, such as a sync, says nothing, and
 * with the padlock, the padlock plays the change instead.
 */
@Composable
internal fun rememberCoinLockConfirmation(
  model: CoinLockSliderModel,
  gesture: CoinLockGesture,
): Boolean? {
  var confirmation by remember { mutableStateOf<Boolean?>(null) }
  // What the slider last showed as saved. It isn't state, since learning it changes nothing.
  val savedLocked = remember { BooleanHolder(model.isLocked) }
  LaunchedEffect(model.showsPadlock, model.isLocked, model.isEnabled, model.isConfirmingUnlock) {
    // A change shows as saved once the slider can be slid again.
    if (model.showsPadlock || !model.isEnabled) return@LaunchedEffect
    if (model.isLocked == savedLocked.value) {
      gesture.disarmUnsaved(model.isLocked, model.isConfirmingUnlock)
      return@LaunchedEffect
    }
    savedLocked.value = model.isLocked
    if (gesture.armedFor != model.isLocked) return@LaunchedEffect
    gesture.armedFor = null
    confirmation = model.isLocked
    try {
      delay(CONFIRMATION_MILLIS)
    } finally {
      // Also when the customer slides again, or the unlock sheet opens, before it's done.
      confirmation = null
    }
  }
  return confirmation
}

private class BooleanHolder(var value: Boolean)

/** Springs the handle to where it belongs for what the screen shows, or the change it asked for. */
@Composable
private fun SettleHandle(
  model: CoinLockSliderModel,
  gesture: CoinLockGesture,
) {
  val target = gesture.targetFor(model)
  SideEffect { gesture.settle(model) }
  val isDragging = gesture.dragPosition != null
  LaunchedEffect(target, isDragging, gesture.releases) {
    if (!isDragging) {
      gesture.settled.animateTo(
        targetValue = target,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMediumLow)
      )
      gesture.isReturning = false
    }
  }
}

/** Reads as a switch to screen readers, which flip it with a tap. */
private fun Modifier.coinLockSemantics(
  model: CoinLockSliderModel,
  onCommit: () -> Unit,
): Modifier =
  semantics(mergeDescendants = true) {
    role = Role.Switch
    contentDescription = "Lock this UTXO"
    stateDescription = if (model.isLocked) "Locked" else "Unlocked"
    if (model.isEnabled) {
      onClick(label = if (model.isLocked) "Unlock" else "Lock") {
        onCommit()
        true
      }
    } else {
      disabled()
    }
  }

/**
 * Lets keyboard and D-pad customers focus the slider and flip it with Enter or Space, with a ring
 * around it while it has focus. Pointers still have to slide it.
 */
@Composable
private fun Modifier.coinLockKeys(
  isEnabled: Boolean,
  onCommit: () -> Unit,
): Modifier {
  val interactionSource = remember { MutableInteractionSource() }
  val isFocused by interactionSource.collectIsFocusedAsState()
  val focusRing = if (isFocused) WalletTheme.colors.foreground else Color.Transparent
  return this
    .border(width = 2.dp, color = focusRing, shape = CircleShape)
    .onKeyEvent { event ->
      val isActivation = event.key == Key.Enter || event.key == Key.NumPadEnter ||
        event.key == Key.Spacebar || event.key == Key.DirectionCenter
      if (!isEnabled || !isActivation) return@onKeyEvent false
      // Flips once the key comes up, and holds the key down so it doesn't repeat or scroll.
      if (event.type == KeyEventType.KeyUp) onCommit()
      true
    }
    .focusable(enabled = isEnabled, interactionSource = interactionSource)
}

/**
 * The slider's label, with a glint that sweeps across it the way the handle slides, then rests
 * before it sweeps again. It's drawn as a mask and painted afterward, so the part over the fill
 * takes the fill's contrasting color and the rest takes the track's, wherever [fillEdgePx] is.
 *
 * @param progress how far the customer has slid. The label gives way to "Release to…" near the end.
 */
@Composable
private fun ShimmerLabel(
  text: String,
  slidesRight: Boolean,
  fillEdgePx: Float,
  progress: Float,
  modifier: Modifier = Modifier,
) {
  val colors = WalletTheme.colors
  val textOnTrack = colors.foreground
  val textOnFill = colors.background
  // The glint is read while drawing, so it redraws the label without recomposing the slider.
  val reduceMotion = rememberCoinLockReduceMotion()
  val sweep = rememberInfiniteTransition(label = "coin-lock-shimmer").animateFloat(
    initialValue = 0f,
    targetValue = 1f,
    animationSpec = infiniteRepeatable(
      animation = tween(durationMillis = SHIMMER_MILLIS, easing = LinearEasing),
      repeatMode = RepeatMode.Restart
    ),
    label = "coin-lock-shimmer-sweep"
  )
  Label(
    text = text,
    modifier = modifier
      .fillMaxWidth()
      .graphicsLayer {
        alpha = 1f - progressBetween(progress, 0.75f, COMMIT_PROGRESS)
        compositingStrategy = CompositingStrategy.Offscreen
      }
      .drawWithContent {
        drawContent()
        val edge = fillEdgePx.coerceIn(0f, size.width)
        // With reduced motion the label holds still, a little brighter so it reads without a glint.
        val crossing = if (reduceMotion) 1f else progressBetween(sweep.value, 0f, SHIMMER_SWEEP)
        val restingAlpha = if (reduceMotion) 0.72f else 0.42f
        val halfBand = size.width * 0.18f
        val travel = lerpFloat(-halfBand, size.width + halfBand, crossing)
        val glintX = if (slidesRight) travel else size.width - travel
        drawRect(
          brush = shimmerBrush(textOnFill, glintX, halfBand, restingAlpha, isGlinting = crossing < 1f),
          size = Size(edge, size.height),
          blendMode = BlendMode.SrcIn
        )
        drawRect(
          brush = shimmerBrush(textOnTrack, glintX, halfBand, restingAlpha, isGlinting = crossing < 1f),
          topLeft = Offset(edge, 0f),
          size = Size(size.width - edge, size.height),
          blendMode = BlendMode.SrcIn
        )
      }
      .padding(horizontal = THUMB_SIZE + THUMB_INSET * 2),
    type = LabelType.Body2MonoCaps,
    alignment = TextAlign.Center,
    // Only its shape shows: the mask above paints it.
    color = Color.Black
  )
}

/**
 * The handle, with its own small padlock. Sliding it ticks harder and closer together the further
 * it goes, and letting go at the end calls [onCommit].
 *
 * @param travelPx how far the handle moves from one end to the other.
 */
@Composable
private fun SliderThumb(
  model: CoinLockSliderModel,
  gesture: CoinLockGesture,
  haptics: CoinLockHaptics,
  travelPx: Float,
  onCommit: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = WalletTheme.colors
  // The handle is the fill's color on the track, and the screen's color on the fill.
  val thumbColor by animateColorAsState(
    targetValue = if (model.isLocked) colors.background else colors.inverseBackground,
    label = "coin-lock-thumb"
  )
  val thumbIconColor by animateColorAsState(
    targetValue = if (model.isLocked) colors.inverseBackground else colors.background,
    label = "coin-lock-thumb-icon"
  )
  val slideHaptics = remember(haptics) { SlideHaptics(haptics) }
  val scope = rememberStableCoroutineScope()
  val currentModel by rememberUpdatedState(model)
  val currentTravelPx by rememberUpdatedState(travelPx)
  val currentOnCommit by rememberUpdatedState(onCommit)

  fun drag(deltaPx: Float) {
    gesture.dragPosition = (gesture.position + deltaPx / currentTravelPx).coerceIn(0f, 1f)
    slideHaptics.slid(gesture.progressToward(currentModel.isLocked))
  }

  // Letting go at the end flips the lock. A drag the system cancels, or one cut short because the
  // slider stopped taking drags, only sends the handle back.
  fun release(isCanceled: Boolean) {
    val released = gesture.dragPosition ?: return
    val progress = gesture.progressToward(currentModel.isLocked)
    gesture.isReturning = true
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
      gesture.settled.snapTo(released)
      gesture.dragPosition = null
      gesture.releases++
      when {
        isCanceled -> Unit
        progress >= COMMIT_PROGRESS -> currentOnCommit()
        progress > 0.05f -> haptics.slipBack()
      }
    }
  }

  val isDraggable = model.isEnabled && !gesture.isFlourishing
  Box(
    modifier = modifier
      .size(THUMB_SIZE)
      .clip(CircleShape)
      .background(thumbColor)
      .pointerInput(isDraggable) {
        if (!isDraggable) return@pointerInput
        try {
          detectHorizontalDragGestures(
            onDragStart = {
              gesture.dragPosition = gesture.settled.value
              slideHaptics.start(gesture.progressToward(currentModel.isLocked))
            },
            onDragEnd = { release(isCanceled = false) },
            onDragCancel = { release(isCanceled = true) },
            onHorizontalDrag = { change, deltaPx ->
              change.consume()
              drag(deltaPx)
            }
          )
        } finally {
          release(isCanceled = true)
        }
      },
    contentAlignment = Alignment.Center
  ) {
    Canvas(
      modifier = Modifier
        .size(THUMB_PADLOCK_SIZE)
        .graphicsLayer {
          // The handle's padlock fades in as the fullscreen one fades out.
          alpha = gesture.handleLockAlpha * if (model.isEnabled || gesture.isFlourishing) 1f else 0.5f
        }
    ) {
      drawDotPadlock(
        center = Offset(size.width / 2f, size.height / 2f),
        sizePx = size.width,
        color = thumbIconColor,
        // The handle's padlock closes as it slides toward locked, and opens toward unlocked.
        shackle = 1f - gesture.position
      )
    }
  }
}

/**
 * The haptics while the customer slides. Ticks come closer together and harder the further the
 * handle goes, so they build to a rumble near the end, then a snap once letting go would flip it.
 */
private class SlideHaptics(private val haptics: CoinLockHaptics) {
  private var lastTick = 0f
  private var isArmed = false

  fun start(progress: Float) {
    lastTick = progress
    isArmed = false
  }

  fun slid(progress: Float) {
    if (abs(progress - lastTick) >= tickSpacing(progress)) {
      lastTick = progress
      haptics.tick(intensity = 0.18f + 0.82f * progress.pow(1.5f))
    }
    if (!isArmed && progress >= COMMIT_PROGRESS) {
      isArmed = true
      haptics.armed()
    } else if (isArmed && progress < COMMIT_PROGRESS - 0.04f) {
      isArmed = false
    }
  }
}

/** Paints the label [color] at [restingAlpha], with a bright band around [glintX] while [isGlinting]. */
private fun shimmerBrush(
  color: Color,
  glintX: Float,
  halfBand: Float,
  restingAlpha: Float,
  isGlinting: Boolean,
): Brush {
  val dim = color.copy(alpha = color.alpha * restingAlpha)
  if (!isGlinting) return SolidColor(dim)
  return Brush.horizontalGradient(
    0f to dim,
    0.5f to color,
    1f to dim,
    startX = glintX - halfBand,
    endX = glintX + halfBand
  )
}

/** Progress between ticks: wide at the start, and close together near the end. */
private fun tickSpacing(progress: Float): Float = lerpFloat(0.075f, 0.016f, progress.pow(1.2f))
