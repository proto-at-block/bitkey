package build.wallet.ui.components.forms

import androidx.compose.runtime.compositionLocalOf

/**
 * The layout a form screen uses for its content. Folding or unfolding an iPhone Duo switches it,
 * which moves the form's content and clears focus, so a [TextField] that had focus takes it back.
 */
enum class FormLayout {
  OneColumn,
  CenteredColumn,
  TwoColumns,
}

/** The [FormLayout] of the form screen around this content, if any. */
@Suppress("CompositionLocalAllowlist")
val LocalFormLayout = compositionLocalOf<FormLayout?> { null }
