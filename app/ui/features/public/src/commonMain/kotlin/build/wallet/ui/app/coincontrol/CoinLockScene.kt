package build.wallet.ui.app.coincontrol

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import build.wallet.ui.app.coincontrol.DotPadlock.drawDotPadlock
import build.wallet.ui.components.label.Label
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * One frame of the fullscreen padlock: what the padlock, its ripples, the scrim and the label look
 * like. Built by [scrubFrame], [lockFlourishFrame] and [unlockFlourishFrame], so a frame can be
 * drawn without running the animation.
 *
 * @property assembly how many of the padlock's dots are lit, from 0 to 1.
 * @property shackle how open the shackle is, from 0 to 1, overshooting past 1.
 * @property scale the padlock's size, where 1 is its resting size.
 * @property shake how much the padlock trembles, from 0 to 1.
 * @property handleLockAlpha how visible the slider handle's own padlock is. The big padlock fades
 * out as it fades in.
 * @property rings each ripple's progress from 0 to 1. Rings at 0 or 1 aren't drawn.
 * @property scrimAlpha how opaque the background behind the padlock is.
 * @property cover how far the scrim reaches down: 0 stops above the slider, 1 covers it.
 * @property sweepsRight whether the dots light up left to right as [assembly] rises. As it falls,
 * the dots that lit up last go out first.
 */
internal data class CoinLockFrame(
  val assembly: Float,
  val shackle: Float,
  val scale: Float = 1f,
  val shake: Float = 0f,
  val keyholeScale: Float = 1f,
  val handleLockAlpha: Float = 1f,
  val rings: List<Float> = emptyList(),
  val scrimAlpha: Float,
  val cover: Float = 0f,
  val label: String? = null,
  val labelAlpha: Float = 0f,
  val padlockAlpha: Float = 1f,
  val sweepsRight: Boolean = true,
) {
  val isVisible: Boolean get() = scrimAlpha > 0.001f || (assembly > 0f && padlockAlpha > 0f)

  /**
   * This frame [pulse] of the way into a breath while a lock change saves: the keyhole swells, the
   * padlock grows a little and dims. With [reduceMotion], it only dims, and [rememberSavePulse]
   * holds it dimmed rather than breathing.
   */
  fun pulsedBy(
    pulse: Float,
    reduceMotion: Boolean,
  ): CoinLockFrame {
    if (pulse <= 0f) return this
    val dimmed = copy(padlockAlpha = padlockAlpha * (1f - 0.3f * pulse))
    return if (reduceMotion) {
      dimmed
    } else {
      dimmed.copy(scale = scale * (1f + 0.04f * pulse), keyholeScale = keyholeScale * (1f + 0.6f * pulse))
    }
  }

  /** This frame, faded to [alpha] of how it shows. */
  fun fadedTo(alpha: Float): CoinLockFrame =
    copy(scrimAlpha = scrimAlpha * alpha, labelAlpha = labelAlpha * alpha, padlockAlpha = padlockAlpha * alpha)
}

internal enum class CoinLockFlourish { Lock, Unlock }

private const val MAX_SCRIM_ALPHA = 0.96f
private const val LOCK_FLOURISH_MILLIS = 1500
private const val UNLOCK_FLOURISH_MILLIS = 1150
private const val CANCEL_FADE_MILLIS = 280
private const val SAVE_PULSE_DELAY_MILLIS = 400L
private const val SAVE_PULSE_HALF_MILLIS = 650
private const val SAVE_PULSE_SETTLE_MILLIS = 160

/**
 * The padlock while the customer slides. Its dots light up in a sweep the way the handle slides.
 * Sliding toward locked lights an open padlock and swivels the shackle back over the body; sliding
 * toward unlocked lights a closed padlock, then lifts the shackle and swivels it all the way open.
 *
 * @param progress how far the customer has slid toward the other state, from 0 to 1.
 */
internal fun scrubFrame(
  isLocked: Boolean,
  progress: Float,
  reduceMotion: Boolean,
): CoinLockFrame {
  val p = progress.coerceIn(0f, 1f)
  val shackle = when {
    // With reduced motion the padlock holds the pose it's heading to and only fades in.
    reduceMotion -> if (isLocked) 1f else 0f
    isLocked -> progressBetween(p, 0.4f, 1f)
    else -> 1f - 0.75f * progressBetween(p, 0.8f, 1f)
  }
  return CoinLockFrame(
    assembly = if (reduceMotion) 1f else progressBetween(p, 0f, if (isLocked) 0.6f else 0.8f),
    shackle = shackle,
    shake = if (reduceMotion) 0f else progressBetween(p, 0.72f, 1f).let { it * it },
    scrimAlpha = MAX_SCRIM_ALPHA * easeOutCubic(progressBetween(p, 0f, 0.6f)),
    padlockAlpha = if (reduceMotion) p else 1f,
    label = if (p >= COMMIT_PROGRESS) {
      if (isLocked) "Release to unlock" else "Release to lock"
    } else {
      null
    },
    labelAlpha = progressBetween(p, COMMIT_PROGRESS - 0.04f, 1f),
    // The dots light up the way the handle slides.
    sweepsRight = !isLocked
  )
}

/**
 * The flourish once the coin locks: the shackle snaps shut, the keyhole flashes, and rings of dots
 * ripple out to the edges. Then the big padlock's dots go out in a sweep the way the handle slid,
 * as they do for an unlock, while the slider handle's padlock fades in.
 *
 * @param fraction how far through the flourish, from 0 to 1.
 */
internal fun lockFlourishFrame(
  fraction: Float,
  reduceMotion: Boolean,
): CoinLockFrame {
  val f = fraction.coerceIn(0f, 1f)
  if (reduceMotion) {
    return CoinLockFrame(
      assembly = 1f,
      shackle = 0f,
      scrimAlpha = MAX_SCRIM_ALPHA * (1f - progressBetween(f, 0.6f, 1f)),
      cover = 1f - progressBetween(f, 0.6f, 1f),
      label = "Locked",
      labelAlpha = progressBetween(f, 0f, 0.15f) * (1f - progressBetween(f, 0.55f, 0.8f)),
      padlockAlpha = 1f - progressBetween(f, 0.6f, 1f),
      handleLockAlpha = progressBetween(f, 0.7f, 1f)
    )
  }
  // From a quarter open to shut, with a bump as it lands.
  val snap = easeInCubic(progressBetween(f, 0f, 0.09f))
  val bump = progressBetween(f, 0.07f, 0.3f).let { if (it <= 0f || it >= 1f) 0f else sin(it * PI_F) }
  val sweepOut = easeInCubic(progressBetween(f, 0.56f, 0.9f))
  return CoinLockFrame(
    assembly = 1f - sweepOut,
    shackle = 0.25f * (1f - snap),
    // The dots leave the way the handle slid: left to right.
    sweepsRight = false,
    scale = 1f + 0.1f * bump,
    keyholeScale = 1f + 0.7f * bump,
    rings = listOf(0.08f, 0.16f, 0.24f).map { start -> progressBetween(f, start, start + 0.55f) },
    handleLockAlpha = progressBetween(f, 0.7f, 0.94f),
    scrimAlpha = MAX_SCRIM_ALPHA * (1f - progressBetween(f, 0.68f, 1f)),
    cover = progressBetween(f, 0f, 0.1f) * (1f - progressBetween(f, 0.62f, 0.8f)),
    label = "Locked",
    labelAlpha = progressBetween(f, 0.12f, 0.28f) * (1f - progressBetween(f, 0.58f, 0.7f))
  )
}

/**
 * The flourish once the coin unlocks: the shackle swivels open with a little wobble as rings ripple
 * out to the edges, then the dots go out in a sweep the way the handle slid.
 *
 * @param fraction how far through the flourish, from 0 to 1.
 */
internal fun unlockFlourishFrame(
  fraction: Float,
  reduceMotion: Boolean,
): CoinLockFrame {
  val f = fraction.coerceIn(0f, 1f)
  if (reduceMotion) {
    return CoinLockFrame(
      assembly = 1f,
      shackle = 1f,
      scrimAlpha = MAX_SCRIM_ALPHA * (1f - progressBetween(f, 0.6f, 1f)),
      cover = 1f - progressBetween(f, 0.6f, 1f),
      label = "Unlocked",
      labelAlpha = progressBetween(f, 0f, 0.15f) * (1f - progressBetween(f, 0.55f, 0.8f)),
      padlockAlpha = 1f - progressBetween(f, 0.6f, 1f)
    )
  }
  // Swivels past open, then wobbles back and forth as it settles.
  val pop = easeOutCubic(progressBetween(f, 0f, 0.12f))
  val wobble = progressBetween(f, 0.12f, 0.42f)
  val shackle = if (f < 0.12f) {
    lerpFloat(1f, 1.07f, pop)
  } else {
    1f + 0.07f * cos(wobble * PI_F * 2.5f) * (1f - wobble) * (1f - wobble)
  }
  val sweepOut = easeInCubic(progressBetween(f, 0.32f, 0.82f))
  return CoinLockFrame(
    assembly = 1f - sweepOut,
    shackle = shackle,
    // The dots leave the way the handle slid: right to left.
    sweepsRight = true,
    scale = 1f + 0.06f * sin(progressBetween(f, 0f, 0.3f) * PI_F),
    // Pulses out as the shackle pops open, like the lock's as it shuts.
    rings = listOf(0.08f, 0.16f, 0.24f).map { start -> progressBetween(f, start, start + 0.55f) },
    scrimAlpha = MAX_SCRIM_ALPHA * (1f - progressBetween(f, 0.6f, 0.95f)),
    cover = progressBetween(f, 0f, 0.1f) * (1f - progressBetween(f, 0.6f, 0.85f)),
    label = "Unlocked",
    labelAlpha = progressBetween(f, 0.1f, 0.25f) * (1f - progressBetween(f, 0.55f, 0.7f))
  )
}

/**
 * Covers the screen with the dots padlock while the customer slides, and plays a flourish once
 * the lock changes. It doesn't take touches, so sliding keeps working under it.
 *
 * A flourish only plays for a change the slider asked for, not one that arrives from elsewhere,
 * like a sync, and only once that change has saved.
 *
 * @param isConfirmingUnlock whether the unlock sheet is up. Canceling it fades the padlock out.
 * @param isSaving whether a lock change is saving. The screen shows the change while it saves, so
 * the padlock holds the flourish's first pose until it's saved, then plays it. A save that fails
 * plays none.
 */
@Composable
internal fun CoinLockOverlay(
  isLocked: Boolean,
  isConfirmingUnlock: Boolean,
  isSaving: Boolean,
  gesture: CoinLockGesture,
  modifier: Modifier = Modifier,
) {
  val reduceMotion = rememberCoinLockReduceMotion()
  val haptics = rememberCoinLockHaptics()
  var flourish by remember { mutableStateOf<CoinLockFlourish?>(null) }
  val flourishProgress = remember { Animatable(0f) }
  var previousLocked by remember { mutableStateOf(isLocked) }

  LaunchedEffect(isLocked, isSaving) {
    if (isSaving) return@LaunchedEffect
    if (isLocked == previousLocked) {
      gesture.disarmUnsaved(isLocked, isConfirmingUnlock)
      return@LaunchedEffect
    }
    previousLocked = isLocked
    flourish = null
    gesture.isFlourishing = false
    if (gesture.armedFor != isLocked) return@LaunchedEffect
    gesture.armedFor = null
    val kind = if (isLocked) CoinLockFlourish.Lock else CoinLockFlourish.Unlock
    try {
      flourish = kind
      playFlourish(kind, gesture, haptics, flourishProgress, reduceMotion)
    } finally {
      flourish = null
      gesture.isFlourishing = false
      gesture.handleLockAlpha = 1f
    }
  }

  val savePulse = rememberSavePulse(isSaving, reduceMotion)
  val frame = overlayFrame(
    flourish = flourish,
    flourishFraction = if (flourish != null) flourishProgress.value else 0f,
    previousLocked = previousLocked,
    canceled = rememberCanceledFrame(isLocked, isConfirmingUnlock, gesture, reduceMotion),
    isLocked = isLocked,
    isConfirmingUnlock = isConfirmingUnlock,
    gesture = gesture,
    reduceMotion = reduceMotion
  )?.pulsedBy(savePulse, reduceMotion)
  if (frame == null || !frame.isVisible) return
  CoinLockScene(
    frame = frame,
    progress = gesture.progressToward(isLocked),
    sliderTopInRoot = gesture.sliderTopInRoot,
    modifier = modifier
  )
}

/**
 * What the overlay draws: the flourish playing, or a slide the customer made, or the unlock it's
 * waiting on. A lock change from elsewhere, like a sync, moves the handle without covering the
 * screen, so it's `null`.
 */
private fun overlayFrame(
  flourish: CoinLockFlourish?,
  flourishFraction: Float,
  previousLocked: Boolean,
  canceled: CoinLockFrame?,
  isLocked: Boolean,
  isConfirmingUnlock: Boolean,
  gesture: CoinLockGesture,
  reduceMotion: Boolean,
): CoinLockFrame? {
  // Until the flourish starts, the padlock holds its first frame rather than flashing the slider's
  // empty scrub: for the frame the lock changes, and for as long as the change takes to save.
  val starting = when {
    isLocked == previousLocked || gesture.armedFor != isLocked -> null
    isLocked -> CoinLockFlourish.Lock
    else -> CoinLockFlourish.Unlock
  }
  return when (flourish ?: starting) {
    CoinLockFlourish.Lock -> lockFlourishFrame(flourishFraction, reduceMotion)
    CoinLockFlourish.Unlock -> unlockFlourishFrame(flourishFraction, reduceMotion)
    null -> canceled ?: if (gesture.isScrubbing || isConfirmingUnlock) {
      scrubFrame(isLocked, gesture.progressToward(isLocked), reduceMotion)
    } else {
      null
    }
  }
}

/**
 * How far into a breath the padlock is while a lock change saves, from 0 to 1. It's 0 for a quick
 * save, and starts breathing once the save has taken [SAVE_PULSE_DELAY_MILLIS], so a slow one
 * looks like it's working rather than stuck. It eases back to 0 once the save is done.
 *
 * With [reduceMotion], it holds at 1 instead of breathing. Android's Remove animations makes every
 * tween finish at once, so a breathing loop would flicker the padlock.
 */
@Composable
private fun rememberSavePulse(
  isSaving: Boolean,
  reduceMotion: Boolean,
): Float {
  val pulse = remember { Animatable(0f) }
  LaunchedEffect(isSaving, reduceMotion) {
    if (!isSaving) {
      pulse.animateTo(targetValue = 0f, animationSpec = tween(SAVE_PULSE_SETTLE_MILLIS))
      return@LaunchedEffect
    }
    delay(SAVE_PULSE_DELAY_MILLIS)
    if (reduceMotion) {
      pulse.snapTo(1f)
      return@LaunchedEffect
    }
    while (true) {
      pulse.animateTo(targetValue = 1f, animationSpec = tween(SAVE_PULSE_HALF_MILLIS, easing = FastOutSlowInEasing))
      pulse.animateTo(targetValue = 0f, animationSpec = tween(SAVE_PULSE_HALF_MILLIS, easing = FastOutSlowInEasing))
    }
  }
  return pulse.value
}

/** Plays the [kind] flourish to its end, with its haptics. */
private suspend fun playFlourish(
  kind: CoinLockFlourish,
  gesture: CoinLockGesture,
  haptics: CoinLockHaptics,
  progress: Animatable<Float, AnimationVector1D>,
  reduceMotion: Boolean,
) = coroutineScope {
  val isLock = kind == CoinLockFlourish.Lock
  gesture.isFlourishing = true
  if (isLock) gesture.handleLockAlpha = 0f
  progress.snapTo(0f)
  launch {
    if (isLock) {
      haptics.lockSnap()
      delay(140)
      haptics.locked()
    } else {
      haptics.unlockPop()
      delay(130)
      haptics.unlocked()
    }
  }
  progress.animateTo(
    targetValue = 1f,
    animationSpec = tween(
      durationMillis = if (isLock) LOCK_FLOURISH_MILLIS else UNLOCK_FLOURISH_MILLIS,
      easing = LinearEasing
    )
  ) {
    gesture.handleLockAlpha = if (isLock) lockFlourishFrame(value, reduceMotion).handleLockAlpha else 1f
  }
}

/**
 * The padlock as it stood behind the unlock sheet, fading out, once the customer cancels the
 * unlock. That way it doesn't unwind as the handle springs back. It holds until the handle is
 * back, so it doesn't build again, then it's null.
 */
@Composable
private fun rememberCanceledFrame(
  isLocked: Boolean,
  isConfirmingUnlock: Boolean,
  gesture: CoinLockGesture,
  reduceMotion: Boolean,
): CoinLockFrame? {
  var canceledFrame by remember { mutableStateOf<CoinLockFrame?>(null) }
  val cancelFade = remember { Animatable(1f) }
  var wasConfirmingUnlock by remember { mutableStateOf(isConfirmingUnlock) }
  LaunchedEffect(isConfirmingUnlock) {
    val canceled = wasConfirmingUnlock && !isConfirmingUnlock && isLocked
    wasConfirmingUnlock = isConfirmingUnlock
    if (!canceled) return@LaunchedEffect
    try {
      canceledFrame = scrubFrame(isLocked = true, progress = 1f, reduceMotion = reduceMotion)
      cancelFade.snapTo(1f)
      cancelFade.animateTo(targetValue = 0f, animationSpec = tween(CANCEL_FADE_MILLIS))
      snapshotFlow { gesture.dragPosition != null || !gesture.settled.isRunning }.first { it }
    } finally {
      canceledFrame = null
    }
  }
  return canceledFrame?.fadedTo(cancelFade.value)
}

/**
 * Draws one [frame] over the whole screen.
 *
 * @param progress how far the customer has slid, which drives the padlock's trembling.
 * @param sliderTopInRoot the top of the slider, where the scrim fades out while sliding.
 */
@Composable
internal fun CoinLockScene(
  frame: CoinLockFrame,
  modifier: Modifier = Modifier,
  progress: Float = 1f,
  sliderTopInRoot: Float = Float.NaN,
) {
  val colors = WalletTheme.colors
  val density = LocalDensity.current
  var originInRoot by remember { mutableStateOf(Offset.Zero) }

  BoxWithConstraints(
    modifier = modifier
      .fillMaxSize()
      .onGloballyPositioned { originInRoot = it.positionInRoot() }
  ) {
    val widthPx = constraints.maxWidth.toFloat()
    val heightPx = constraints.maxHeight.toFloat()
    val restingSize = minOf(widthPx * 0.5f, heightPx * 0.3f)
    val restingCenter = Offset(widthPx / 2f, heightPx * 0.4f)
    val center = restingCenter
    val size = restingSize * frame.scale
    val shakePx = with(density) { 3.dp.toPx() } * frame.shake
    val shake = Offset(sin(progress * 173f) * shakePx, cos(progress * 211f) * shakePx * 0.5f)
    val sliderTop = (sliderTopInRoot - originInRoot.y).takeIf { !it.isNaN() } ?: heightPx
    val fadeStart = lerpFloat(sliderTop - with(density) { 72.dp.toPx() }, heightPx * 2, frame.cover)
    val fadeEnd = lerpFloat(sliderTop - with(density) { 12.dp.toPx() }, heightPx * 2 + 1, frame.cover)
    val ringReach = hypot(widthPx, heightPx)
    // Dark dots on a light screen read fainter than light dots glow on a dark one, so in light
    // mode the rings' dots are bigger and fade more slowly.
    val isLightScreen = colors.background.luminance() > 0.5f
    val ringDotRadius = with(density) { (if (isLightScreen) 3.5.dp else 2.5.dp).toPx() }

    Canvas(Modifier.fillMaxSize()) {
      drawRect(
        brush = Brush.verticalGradient(
          0f to colors.background.copy(alpha = frame.scrimAlpha),
          1f to colors.background.copy(alpha = 0f),
          startY = fadeStart,
          endY = fadeEnd
        )
      )
      frame.rings.forEachIndexed { index, ring ->
        if (ring <= 0f || ring >= 1f) return@forEachIndexed
        val eased = easeOutCubic(ring)
        drawDotRing(
          center = center,
          radius = lerpFloat(restingSize * 0.55f, ringReach, eased),
          count = 36 + index * 10,
          dotRadius = ringDotRadius * (1f - (if (isLightScreen) 0.3f else 0.5f) * eased),
          color = colors.foreground,
          alpha = if (isLightScreen) 1f - ring * ring else (1f - ring) * (1f - ring) * 0.8f,
          rotation = index * 0.35f + eased * 0.4f
        )
      }
      drawDotPadlock(
        center = center + shake,
        sizePx = size,
        color = colors.foreground,
        assembly = frame.assembly,
        shackle = frame.shackle,
        keyholeScale = frame.keyholeScale,
        alpha = frame.padlockAlpha,
        sweepsRight = frame.sweepsRight
      )
    }

    if (frame.label != null && frame.labelAlpha > 0f) {
      val labelTop = (restingCenter.y + restingSize * 0.62f).roundToInt()
      Box(
        modifier = Modifier
          .fillMaxSize()
          .wrapContentSize(Alignment.TopCenter)
          .offset { IntOffset(0, labelTop) }
          .graphicsLayer { alpha = frame.labelAlpha }
      ) {
        Label(
          text = frame.label,
          type = LabelType.Title1,
          alignment = TextAlign.Center
        )
      }
    }
  }
}

private const val PI_F = kotlin.math.PI.toFloat()
