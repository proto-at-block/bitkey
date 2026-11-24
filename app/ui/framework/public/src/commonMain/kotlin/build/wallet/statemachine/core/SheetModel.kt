package build.wallet.statemachine.core

import build.wallet.statemachine.core.SheetSize.DEFAULT
import dev.zacsweers.redacted.annotations.Redacted
import kotlin.time.Duration

/**
 * Model for the sheet, this should be used in along with [ScreenModel].
 *
 * @param [onClosed] called whenever the sheet gets closed. A state machine should always implement
 * @param [body] model content of the sheet.
 * @param [delayOnExpandedWindows] on expanded windows, how long the screen shows on its own before
 * the sheet comes up, so a video behind it can get going first. Compact windows show it right away.
 */
@Redacted
data class SheetModel(
  val size: SheetSize = DEFAULT,
  val dragHandleTreatment: SheetDragHandleTreatment = SheetDragHandleTreatment.STANDARD,
  val onClosed: () -> Unit,
  val body: BodyModel,
  val delayOnExpandedWindows: Duration = Duration.ZERO,
)

enum class SheetSize {
  // This uses the size of the contents on the sheet to determine the sheet size
  DEFAULT,

  /* This uses a min size of 40% of the screen and uses the `DEFAULT` sizing if the contents
   * takes up > 40%, this can be used if there is series of bottom sheets that need to be displayed
   * and we want to keep sizing consistent */
  MIN40,

  // This brings the sheet to the full size
  FULL,
}

/**
 * Specifies how we want content to be aligned vertically
 */
enum class VerticalAlignment {
  /**
   * Contents are aligned to the top of the sheet
   */
  TOP,

  /**
   * Contents are aligned to the center of the sheet
   */
  CENTER,
}

enum class SheetDragHandleTreatment {
  // Standard sheet with a reserved drag handle area above the content.
  STANDARD,

  // Drag handle overlays the sheet content so content can extend behind it.
  OVERLAY,
}
