package build.wallet.testing.extensions

import build.wallet.logging.logTesting
import build.wallet.testing.getEnvBoolean
import build.wallet.testing.tags.TestTag.FlakyTest
import io.kotest.assertions.retry
import io.kotest.core.extensions.TestCaseExtension
import io.kotest.core.test.TestCase
import io.kotest.engine.config.TestConfigResolver
import io.kotest.engine.test.TestResult
import kotlin.time.Duration

/**
 * Custom test wrapper that will add a retry loop around any tests that have the `FlakyTest` tag.
 */
class RetryFlakyTestsExtension(
  private val attempts: Int,
  private val timeout: Duration,
  private val delay: Duration,
  private val isRetryEnabled: Boolean = getEnvBoolean("RETRY_TESTS") ?: true,
) : TestCaseExtension {
  override suspend fun intercept(
    testCase: TestCase,
    execute: suspend (TestCase) -> TestResult,
  ): TestResult {
    // testCase.config only holds tags set on the test itself; the resolver also includes tags from
    // parent containers and the spec.
    return if (isRetryEnabled && FlakyTest in TestConfigResolver().tags(testCase)) {
      logTesting { "Running flaky test '${testCase.name.name}' with retry logic" }
      retry(attempts, timeout, delay) {
        val result = execute(testCase)
        if (result.isErrorOrFailure) {
          result.errorOrNull?.let { throw it }
          throw AssertionError("Unknown test failure '${testCase.name.name}', retrying...")
        }
        result
      }
    } else {
      execute(testCase)
    }
  }
}
