package build.wallet.kotest.paparazzi

import app.cash.paparazzi.*
import com.android.ide.common.rendering.api.SessionParams.RenderingMode
import com.android.resources.LayoutDirection
import io.kotest.core.TestConfiguration
import java.io.File

// Recent layoutlib versions have minor rendering differences
// between host OS types.  For linux CI machines, the max difference
// is increased to allow for text antialiasing and color blending
// variance.
// https://github.com/cashapp/paparazzi/issues/1465#issuecomment-2187303002
private val defaultMaxPercentDifference by lazy {
  val isHostMac = System.getProperty("os.name") == "Mac OS X"
  if (isHostMac) {
    0.01
  } else {
    0.027
  }
}

/**
 * Registers [PaparazziExtension].
 *
 * @param rtl if `true`, use right to left layout direction.
 *
 * Usage:
 * ```kotlin
 * class SomeSnapshots : FunSpec({
 *   val paparazzi = paparazziExtension()
 *
 *   test("cool button") {
 *     paparazzi.snapshot {
 *       CoolButton(text = "hi!")
 *     }
 *   }
 * })
 * ```
 */
fun TestConfiguration.paparazziExtension(
  deviceConfig: DeviceConfig = DeviceConfig.PIXEL_6,
  renderingMode: RenderingMode = RenderingMode.SHRINK,
  showSystemUi: Boolean = false,
  maxPercentDifference: Double = defaultMaxPercentDifference,
  rtl: Boolean = false,
  newStoragePath: Boolean = false,
): PaparazziExtension {
  // Name of the spec without "Snapshots" postfix.
  val componentName = requireNotNull(this::class.simpleName).removeSuffix("Snapshots")
  val baseStoragePath = if (newStoragePath) {
    // cwd = app/android/app/ui/public
    "../../../../ui/features/public/snapshots"
  } else {
    "src/test/snapshots/$componentName"
  }
  LayoutlibTouchMode.install()
  val paparazzi = Paparazzi(
    deviceConfig = deviceConfig.copy(
      layoutDirection = if (rtl) LayoutDirection.RTL else LayoutDirection.LTR
    ),
    renderingMode = renderingMode,
    showSystemUi = showSystemUi,
    snapshotHandler = determineHandler(maxPercentDifference, File(baseStoragePath)),
    environment = detectEnvironment().copy(compileSdkVersion = 34),
    supportsRtl = rtl
  )
  return extension(PaparazziExtension(paparazzi = paparazzi, newStoragePath = newStoragePath))
}

// Copied from Paparazzi's internals, except for custom directory path.
private fun determineHandler(
  maxPercentDifference: Double,
  rootDirectory: File,
): SnapshotHandler {
  return if (isVerifying) {
    SnapshotVerifier(maxPercentDifference, rootDirectory = rootDirectory)
  } else {
    HtmlReportWriter(
      maxPercentDifference = maxPercentDifference,
      snapshotRootDirectory = rootDirectory
    )
  }
}

private val isVerifying: Boolean =
  System.getProperty("paparazzi.test.verify")?.toBoolean() == true
