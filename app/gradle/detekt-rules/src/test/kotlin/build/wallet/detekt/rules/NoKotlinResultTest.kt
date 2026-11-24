package build.wallet.detekt.rules

import dev.detekt.api.Config
import dev.detekt.test.lint
import kotlin.test.Test
import kotlin.test.assertEquals

class NoKotlinResultTest {
  private val rule = NoKotlinResult(Config.empty)

  @Test
  fun `reports kotlin Result import`() {
    val code = """
      import kotlin.Result

      class MyService {
        fun doWork(): Result<String> = Result.success("ok")
      }
    """.trimIndent()

    val findings = rule.lint(code)
    assertEquals(1, findings.size)
    assertEquals(
      "Use com.github.michaelbull.result.Result instead of kotlin.Result.",
      findings.first().message
    )
  }

  @Test
  fun `does not report michaelbull Result import`() {
    val code = """
      import com.github.michaelbull.result.Result

      class MyService {
        fun doWork(): Result<String, Error> = Ok("ok")
      }
    """.trimIndent()

    val findings = rule.lint(code)
    assertEquals(0, findings.size)
  }

  @Test
  fun `does not report other kotlin imports`() {
    val code = """
      import kotlin.collections.List
      import kotlin.String

      class MyService {
        fun doWork(): List<String> = emptyList()
      }
    """.trimIndent()

    val findings = rule.lint(code)
    assertEquals(0, findings.size)
  }
}
