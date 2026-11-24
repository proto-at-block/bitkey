package build.wallet.ui.components.video

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import build.wallet.ui.model.video.VideoStartingPosition
import kotlinx.cinterop.*
import platform.AVFoundation.*
import platform.CoreGraphics.CGRectZero
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSURL
import platform.QuartzCore.kCALayerMaxXMinYCorner
import platform.QuartzCore.kCALayerMinXMinYCorner
import platform.UIKit.*
import platform.darwin.NSObjectProtocol

@OptIn(ExperimentalForeignApi::class)
@Composable
actual fun VideoPlayer(
  modifier: Modifier,
  resourcePath: String,
  isLooping: Boolean,
  backgroundColor: Color,
  autoStart: Boolean,
  startingPosition: VideoStartingPosition,
  scalingMode: VideoScalingMode,
  topCornerRadius: Dp,
  allowSurfaceOnTopWorkaround: Boolean,
  videoPlayerCallback: (VideoPlayerHandler) -> Unit,
) {
  val topCornerRadiusPoints = topCornerRadius.value
  val player = remember {
    if (isLooping) {
      AVQueuePlayer()
    } else {
      AVPlayer()
    }
  }
  val playerHandler = remember(resourcePath, isLooping, autoStart) {
    AVPlayerHandler(
      player = player,
      resourcePath = resourcePath,
      isLooping = isLooping,
      autoStart = autoStart
    ).also(videoPlayerCallback)
  }

  DisposableEffect(Unit) {
    // TODO(W-9784): Support pause on will resign
    playerHandler.addBackgroundObservers()
    onDispose {
      playerHandler.removeBackgroundObservers()
      playerHandler.dispose()
    }
  }
  val factory = remember(player, backgroundColor, scalingMode, topCornerRadiusPoints) {
    {
      object : UIView(cValue { CGRectZero }) {
        private val playerLayer = AVPlayerLayer.playerLayerWithPlayer(player)

        init {
          clipsToBounds = true
          layer.cornerRadius = topCornerRadiusPoints.toDouble()
          layer.maskedCorners = kCALayerMinXMinYCorner or kCALayerMaxXMinYCorner
          playerLayer.cornerRadius = topCornerRadiusPoints.toDouble()
          playerLayer.maskedCorners = kCALayerMinXMinYCorner or kCALayerMaxXMinYCorner
          playerLayer.masksToBounds = true
          this.backgroundColor = UIColor.colorWithRed(
            red = backgroundColor.red.toDouble(),
            green = backgroundColor.green.toDouble(),
            blue = backgroundColor.blue.toDouble(),
            alpha = backgroundColor.alpha.toDouble()
          )
          playerLayer.backgroundColor = this.backgroundColor?.CGColor
          playerLayer.videoGravity = when (scalingMode) {
            VideoScalingMode.FIT -> AVLayerVideoGravityResizeAspect
            VideoScalingMode.CROP -> AVLayerVideoGravityResizeAspectFill
          }
          layer.addSublayer(playerLayer)
        }

        override fun layoutSubviews() {
          super.layoutSubviews()
          playerLayer.setFrame(bounds)
        }
      }
    }
  }

  UIKitView(
    factory = factory,
    modifier = modifier
      .fillMaxSize()
      .background(backgroundColor),
    properties = UIKitInteropProperties(
      isInteractive = false,
      isNativeAccessibilityEnabled = false
    )
  )
}

@OptIn(ExperimentalForeignApi::class)
private data class AVPlayerHandler(
  private val player: AVPlayer,
  private val resourcePath: String,
  private val isLooping: Boolean,
  private val autoStart: Boolean,
) : VideoPlayerHandler {
  private var looper: AVPlayerLooper? = null

  // Whether the video should be playing when the app comes back to the foreground. False once the
  // app pauses it, for example while a sheet covers it, so it stays paused.
  private var shouldPlay = autoStart
  private var foregroundObserver: NSObjectProtocol? = null

  init {
    val url = requireNotNull(NSURL.URLWithString(resourcePath)) {
      "Failed to parse URL from '$resourcePath'"
    }
    val item = AVPlayerItem.playerItemWithURL(url)
    player.replaceCurrentItemWithPlayerItem(item)

    if (isLooping) {
      looper = AVPlayerLooper.playerLooperWithPlayer(player as AVQueuePlayer, item)
    }
    if (autoStart) {
      player.play()
    }
  }

  override fun play() {
    shouldPlay = true
    player.play()
  }

  override fun seekTo(position: Int) {
    player.seekToTime(CMTimeMakeWithSeconds(position.toDouble(), 1))
  }

  override fun pause() {
    shouldPlay = false
    player.pause()
  }

  fun addBackgroundObservers() {
    NSNotificationCenter.defaultCenter.apply {
      foregroundObserver = addObserverForName(
        name = UIApplicationWillEnterForegroundNotification,
        `object` = null,
        queue = NSOperationQueue.mainQueue
      ) { _ ->
        if (shouldPlay) player.play()
      }
      addObserver(
        observer = player,
        selector = NSSelectorFromString(player::pause.name),
        name = UIApplicationDidEnterBackgroundNotification,
        `object` = null
      )
    }
  }

  fun removeBackgroundObservers() {
    NSNotificationCenter.defaultCenter.apply {
      foregroundObserver?.let { removeObserver(it) }
      foregroundObserver = null
      removeObserver(
        observer = player,
        name = UIApplicationDidEnterBackgroundNotification,
        `object` = null
      )
    }
  }

  fun dispose() {
    looper = null
  }
}
