package build.wallet.ui.app.coincontrol

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The security waiting period's dots padlock ([build.wallet.statemachine.core.Icon.DotSecurity]),
 * as dots that can be drawn one at a time. Its drawable is 118 dots on a 5dp grid in an 80dp
 * square, so drawing them here lets the shackle open and close and the dots light up and go out.
 */
internal object DotPadlock {
  /** The drawable's grid, top to bottom: `o` is a dot. */
  private val grid = listOf(
    "..oooooooo..",
    ".oooooooooo.",
    ".oo......oo.",
    ".oo......oo.",
    ".oo......oo.",
    ".oo......oo.",
    "oooooooooooo",
    "oooooooooooo",
    "oooo....oooo",
    "oooo.oo.oooo",
    "oooo.oo.oooo",
    "oooo....oooo",
    "oooooooooooo",
    "oooooooooooo"
  )

  /** The drawable's size, in its own units. */
  const val VIEWPORT = 80f
  private const val DOT_RADIUS = 2f
  private const val SHACKLE_ROWS = 6

  /** The shackle's left leg, which it swivels around to open. */
  private const val PIVOT_X = 19.5f

  /** How far the shackle's right leg is from its left leg. */
  private const val SHACKLE_SPAN = 42.5f

  /** How far the shackle rises before it swivels: two rows. */
  private const val MAX_LIFT = 10f

  /** Where the shackle's left leg ends, right above the body. */
  private const val LEG_BOTTOM = 33f

  /**
   * How far the padlock moves right once it's open, so the open padlock, whose shackle hangs off
   * its left side, stays centered.
   */
  private const val OPEN_SHIFT = 18f

  /**
   * - [Shackle] lifts and swivels.
   * - [Leg] fills in the left leg below the lifted shackle, so it still comes out of the body.
   */
  enum class Part { Shackle, Leg, Body, Keyhole }

  /** How much of the padlock lights up at once as the band crosses it, from 0 to 1. */
  private const val SWEEP_BAND = 0.35f

  /** How much larger each dot grows as the band passes it. */
  private const val SWEEP_GLINT = 0.6f

  class Dot(
    val x: Float,
    val y: Float,
    val part: Part,
  )

  val dots: List<Dot> = grid.flatMapIndexed { row, line ->
    line.mapIndexedNotNull { column, char ->
      if (char != 'o') return@mapIndexedNotNull null
      val part = when {
        row < SHACKLE_ROWS -> Part.Shackle
        row in 9..10 && column in 5..6 -> Part.Keyhole
        else -> Part.Body
      }
      Dot(x = 12f + column * 5f, y = 8f + row * 5f, part = part)
    }
  } + listOf(17f, 22f).flatMap { x -> listOf(28f, 33f).map { y -> Dot(x, y, Part.Leg) } }

  /**
   * Draws the padlock centered at [center], [sizePx] wide.
   *
   * The dots light up in place as a band crosses the padlock, each glinting larger as the band
   * passes, like the slider's label. As [assembly] falls, the band goes back the way it came, so
   * the dots it reached last go out first.
   *
   * @param assembly 0 when every dot is out, 1 when they're all lit.
   * @param shackle 0 when the shackle is closed, 1 when it's fully open: lifted, and swiveled a
   * half turn around its left leg so it hangs off the padlock's left side. Past 1 it overshoots.
   * @param keyholeScale grows the keyhole's dots, for a flash when the lock closes.
   * @param sweepsRight whether the band crosses left to right as [assembly] rises.
   */
  fun DrawScope.drawDotPadlock(
    center: Offset,
    sizePx: Float,
    color: Color,
    assembly: Float = 1f,
    shackle: Float = 0f,
    keyholeScale: Float = 1f,
    alpha: Float = 1f,
    sweepsRight: Boolean = true,
  ) {
    if (alpha <= 0f || assembly <= 0f) return
    val unit = sizePx / VIEWPORT
    val lift = shackleLift(shackle)
    val swivel = shackleSwivel(shackle)
    val cosSwivel = cos(swivel)
    val sinSwivel = sin(swivel)
    // Moves right as the shackle swings out to the left, and down as it rises.
    val shiftX = OPEN_SHIFT * (1f - cosSwivel) / 2f
    val shiftY = lift / 2f
    for (dot in dots) {
      var x = dot.x
      var y = dot.y
      var depthScale = 1f
      var visibility = 1f
      when (dot.part) {
        Part.Shackle -> {
          // The shackle turns around its left leg, like a real padlock's: its right side swings
          // back and around to the left. Seen from the front, it narrows and its far dots shrink
          // until it's edge on, then it widens again on the other side.
          val dx = x - PIVOT_X
          x = PIVOT_X + dx * cosSwivel
          y -= lift
          depthScale = 1f - 0.35f * (dx / SHACKLE_SPAN) * abs(sinSwivel)
        }
        // Each leg dot shows once the shackle has risen past it.
        Part.Leg -> visibility = ((lift - (LEG_BOTTOM - y) - 2.5f) / 2.5f).coerceIn(0f, 1f)
        else -> Unit
      }
      val t = sweepArrival(dot, assembly, sweepsRight)
      if (visibility <= 0f || t <= 0f) continue
      x += shiftX
      y += shiftY
      // Pops in, swells as the band's brightest part passes, then settles.
      val size = easeOutCubic((t * 2.5f).coerceAtMost(1f)) * (1f + SWEEP_GLINT * sin(t * PI.toFloat()))
      val radius = DOT_RADIUS * size * depthScale * visibility *
        if (dot.part == Part.Keyhole) keyholeScale else 1f
      drawCircle(
        color = color,
        radius = radius * unit,
        center = Offset(center.x + (x - VIEWPORT / 2) * unit, center.y + (y - VIEWPORT / 2) * unit),
        alpha = (alpha * min(1f, t * 1.6f)).coerceIn(0f, 1f)
      )
    }
  }

  /**
   * How far the band has passed [dot], from 0 before it arrives to 1 once it's behind. The band
   * leans a little, so it crosses the padlock on a slight diagonal.
   */
  private fun sweepArrival(
    dot: Dot,
    assembly: Float,
    sweepsRight: Boolean,
  ): Float {
    if (assembly >= 1f) return 1f
    val across = ((dot.x - 12f) / 55f).let { if (sweepsRight) it else 1f - it }
    val key = across * 0.8f + (dot.y - 8f) / 65f * 0.2f
    val front = assembly * (1f + SWEEP_BAND)
    return ((front - key) / SWEEP_BAND).coerceIn(0f, 1f)
  }

  /** The shackle rises first, then swivels a half turn around its left leg. */
  private fun shackleLift(shackle: Float): Float =
    MAX_LIFT * easeOutCubic((shackle / 0.4f).coerceIn(0f, 1f))

  private fun shackleSwivel(shackle: Float): Float {
    val swing = ((shackle - 0.3f) / 0.7f).coerceIn(0f, 1.3f)
    val eased = if (swing <= 1f) swing * swing * (3f - 2f * swing) else swing
    return eased * PI.toFloat()
  }
}

/** Draws [count] dots evenly around a circle, for the ripple when the lock closes. */
internal fun DrawScope.drawDotRing(
  center: Offset,
  radius: Float,
  count: Int,
  dotRadius: Float,
  color: Color,
  alpha: Float,
  rotation: Float = 0f,
) {
  if (alpha <= 0f) return
  for (index in 0 until count) {
    val angle = rotation + index * 2f * PI.toFloat() / count
    drawCircle(
      color = color,
      radius = dotRadius,
      center = Offset(center.x + cos(angle) * radius, center.y + sin(angle) * radius),
      alpha = alpha.coerceIn(0f, 1f)
    )
  }
}

internal fun easeOutCubic(t: Float): Float {
  val inverse = 1f - t.coerceIn(0f, 1f)
  return 1f - inverse * inverse * inverse
}

internal fun easeInCubic(t: Float): Float {
  val clamped = t.coerceIn(0f, 1f)
  return clamped * clamped * clamped
}

/** How far [value] is from [start] to [end], from 0 to 1. */
internal fun progressBetween(
  value: Float,
  start: Float,
  end: Float,
): Float = ((value - start) / (end - start)).coerceIn(0f, 1f)

internal fun lerpFloat(
  start: Float,
  end: Float,
  fraction: Float,
): Float = start + (end - start) * fraction
