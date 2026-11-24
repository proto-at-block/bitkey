package build.wallet.testing.extensions

import build.wallet.testing.tags.TestTag.FlakyTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.test.TestResult
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeTypeOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class RetryFlakyTestsExtensionTests : FunSpec({
  tags(FlakyTest)

  val extension = RetryFlakyTestsExtension(
    attempts = 2,
    timeout = 1.minutes,
    delay = Duration.ZERO,
    isRetryEnabled = true
  )

  test("retries a test that inherits the FlakyTest tag from its spec") {
    var attempts = 0

    val result = extension.intercept(testCase) {
      attempts++
      if (attempts == 1) {
        TestResult.Failure(Duration.ZERO, AssertionError("flaked"))
      } else {
        TestResult.Success(Duration.ZERO)
      }
    }

    result.shouldBeTypeOf<TestResult.Success>()
    attempts.shouldBe(2)
  }
})
