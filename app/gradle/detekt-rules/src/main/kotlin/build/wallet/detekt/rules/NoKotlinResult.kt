package build.wallet.detekt.rules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtImportDirective

/**
 * Detects imports of `kotlin.Result` which should not be used in the Bitkey codebase.
 *
 * Use `com.github.michaelbull.result.Result` instead. Kotlin's built-in Result does not
 * support custom failure types and is not coroutine-friendly (swallows CancellationException).
 *
 * <noncompliant>
 * import kotlin.Result
 * </noncompliant>
 *
 * <compliant>
 * import com.github.michaelbull.result.Result
 * </compliant>
 */
class NoKotlinResult(config: Config = Config.empty) : Rule(
  config,
  "Use com.github.michaelbull.result.Result instead of kotlin.Result."
) {

  override fun visitImportDirective(importDirective: KtImportDirective) {
    super.visitImportDirective(importDirective)

    val importPath = importDirective.importPath?.pathStr ?: return

    if (importPath == "kotlin.Result") {
      report(
        Finding(
          entity = Entity.from(importDirective),
          message = "Use com.github.michaelbull.result.Result instead of kotlin.Result."
        )
      )
    }
  }
}
