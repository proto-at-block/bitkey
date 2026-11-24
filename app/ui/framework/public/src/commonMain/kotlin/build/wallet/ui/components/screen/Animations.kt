package build.wallet.ui.components.screen

/** This file defines a collection of Transitions for animating content within the App. The
 * definitions for these animations can be found in the Material Design guidelines:
 *
 * https://m2.material.io/develop/android/theming/motion
 */

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/**
 * This defines the Axis for the animation as defined in the Material Design guidelines:
 *
 * https://m2.material.io/develop/android/theming/motion#shared-axis
 */
enum class AxisAnimationDirection {
  Forward,
  Backward,
}

/**
 * This defines the Axis for the animation as defined in the Material Design guidelines:
 *
 * https://m2.material.io/develop/android/theming/motion#shared-axis
 */
enum class Axis {
  X,
  Y,
  Z,
}

private val SharedAxisOffset = 30.dp
private val EnterScales = 1.1f to 0.95f
private val ExitScales = EnterScales.second to EnterScales.first

/**
 * Animation for shared axis, this used for [Root], [RootFullScreen] and [FullScreen] presentations
 * @param axis - [Axis] for the animation
 * @param direction - [AxisAnimationDirection] for the animation, [Forward] for [Push] or [Backward]
 * for [Pop]
 * @return [ContentTransform] with [EnterTransition] and [ExitTransition] for the shared axis
 * animation
 */
fun sharedAxisAnimation(
  axis: Axis,
  direction: AxisAnimationDirection,
  density: Density,
): ContentTransform {
  return when (axis) {
    Axis.X -> SharedXAxisEnterTransition(density, direction) togetherWith SharedXAxisExitTransition(density, direction)
    Axis.Y -> SharedYAxisEnterTransition(density, direction) togetherWith SharedYAxisExitTransition(density, direction)
    Axis.Z -> SharedZAxisEnterTransition(direction) togetherWith SharedZAxisExitTransition(direction)
  }
}

/**
 * Animation for sliding over the view, this used for [Modal] and [ModalFullScreen] presentations
 *
 * @return [ContentTransform] with [EnterTransition] and [ExitTransition] for the slide overlay
 * animation
 */
fun slideOverlayAnimation(direction: AxisAnimationDirection): ContentTransform {
  return when (direction) {
    AxisAnimationDirection.Forward ->
      fadeIn(
        animationSpec =
          tween(
            durationMillis = 300,
            easing = LinearEasing
          )
      ) + slideInVertically(
        animationSpec =
          tween(
            durationMillis = 300,
            easing = FastOutSlowInEasing
          ),
        initialOffsetY = { fullHeight -> fullHeight }
      ) togetherWith fadeOut(
        animationSpec =
          tween(
            durationMillis = 300,
            easing = LinearEasing
          )
      )
    AxisAnimationDirection.Backward ->
      fadeIn(
        animationSpec =
          tween(
            durationMillis = 300,
            easing = LinearEasing
          )
      ) togetherWith fadeOut(
        animationSpec =
          tween(
            durationMillis = 300,
            easing = LinearEasing
          )
      ) +
        slideOutVertically(
          animationSpec =
            tween(
              durationMillis = 300,
              easing = FastOutSlowInEasing
            ),
          targetOffsetY = { fullHeight -> fullHeight }
        )
  }
}

private val SharedXAxisEnterTransition: (Density, AxisAnimationDirection) -> EnterTransition = { density, direction ->
  fadeIn(
    animationSpec =
      tween(
        durationMillis = 210,
        delayMillis = 90,
        easing = LinearOutSlowInEasing
      )
  ) +
    slideInHorizontally(
      animationSpec =
        tween(
          durationMillis = 300
        ),
      initialOffsetX = {
        with(density) {
          val offset = SharedAxisOffset.roundToPx()
          when (direction) {
            AxisAnimationDirection.Forward -> offset
            AxisAnimationDirection.Backward -> -offset
          }
        }
      }
    )
}

private val SharedXAxisExitTransition: (Density, AxisAnimationDirection) -> ExitTransition = { density, direction ->
  fadeOut(
    animationSpec =
      tween(
        durationMillis = 90,
        easing = FastOutLinearInEasing
      )
  ) +
    slideOutHorizontally(
      animationSpec =
        tween(
          durationMillis = 300
        ),
      targetOffsetX = {
        with(density) {
          val offset = SharedAxisOffset.roundToPx()
          when (direction) {
            AxisAnimationDirection.Forward -> -offset
            AxisAnimationDirection.Backward -> offset
          }
        }
      }
    )
}

private val SharedYAxisEnterTransition: (Density, AxisAnimationDirection) -> EnterTransition = { density, direction ->
  fadeIn(
    animationSpec =
      tween(
        durationMillis = 210,
        delayMillis = 90,
        easing = LinearOutSlowInEasing
      )
  ) +
    slideInVertically(
      animationSpec =
        tween(
          durationMillis = 300
        ),
      initialOffsetY = {
        with(density) {
          val offset = SharedAxisOffset.roundToPx()
          when (direction) {
            AxisAnimationDirection.Forward -> offset
            AxisAnimationDirection.Backward -> -offset
          }
        }
      }
    )
}

private val SharedYAxisExitTransition: (Density, AxisAnimationDirection) -> ExitTransition = { density, direction ->
  fadeOut(
    animationSpec =
      tween(
        durationMillis = 90,
        easing = FastOutLinearInEasing
      )
  ) +
    slideOutVertically(
      animationSpec =
        tween(
          durationMillis = 300
        ),
      targetOffsetY = {
        with(density) {
          val offset = SharedAxisOffset.roundToPx()
          when (direction) {
            AxisAnimationDirection.Forward -> -offset
            AxisAnimationDirection.Backward -> offset
          }
        }
      }
    )
}

private val SharedZAxisEnterTransition: (AxisAnimationDirection) -> EnterTransition = { direction ->
  val initialScale =
    when (direction) {
      AxisAnimationDirection.Forward -> EnterScales.first
      AxisAnimationDirection.Backward -> EnterScales.second
    }
  scaleIn(
    initialScale = initialScale,
    animationSpec = spring(stiffness = Spring.StiffnessMediumLow)
  )
}

private val SharedZAxisExitTransition: (AxisAnimationDirection) -> ExitTransition = { direction ->
  val targetScale =
    when (direction) {
      AxisAnimationDirection.Forward -> ExitScales.first
      AxisAnimationDirection.Backward -> ExitScales.second
    }
  scaleOut(targetScale = targetScale, animationSpec = spring(stiffness = Spring.StiffnessMediumLow))
}

val NoAnimation: ContentTransform = EnterTransition.None togetherWith ExitTransition.None

val FadeAnimation: ContentTransform =
  fadeIn(
    animationSpec = tween(durationMillis = 600)
  ) togetherWith fadeOut(animationSpec = tween(durationMillis = 600))

/**
 * Fade-through timing for content that changes in place, such as a button's label: the old content
 * fades out over 90ms, then the new content fades in over 210ms. The same timing as the shared-axis
 * transitions above, without their movement.
 */
private const val FADE_THROUGH_OUT_MILLIS = 90
private const val FADE_THROUGH_IN_MILLIS = 210

/** The length of a fade-through, and of any size change that goes with it. */
const val FADE_THROUGH_DURATION_MILLIS = FADE_THROUGH_OUT_MILLIS + FADE_THROUGH_IN_MILLIS

/** Fades new content in after the old content has faded out. See [fadeThroughExit]. */
fun fadeThroughEnter(): EnterTransition =
  fadeIn(
    animationSpec = tween(
      durationMillis = FADE_THROUGH_IN_MILLIS,
      delayMillis = FADE_THROUGH_OUT_MILLIS,
      easing = LinearOutSlowInEasing
    )
  )

/** Fades old content out before new content fades in. See [fadeThroughEnter]. */
fun fadeThroughExit(): ExitTransition =
  fadeOut(
    animationSpec = tween(
      durationMillis = FADE_THROUGH_OUT_MILLIS,
      easing = FastOutLinearInEasing
    )
  )

/** Resizes content over the length of a fade-through. */
fun <T> fadeThroughSizeSpec(): FiniteAnimationSpec<T> =
  tween(durationMillis = FADE_THROUGH_DURATION_MILLIS, easing = FastOutSlowInEasing)
