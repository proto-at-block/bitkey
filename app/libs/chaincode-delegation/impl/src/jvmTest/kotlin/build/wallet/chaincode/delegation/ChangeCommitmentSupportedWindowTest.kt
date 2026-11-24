package build.wallet.chaincode.delegation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ChangeCommitmentSupportedWindowTest : FunSpec({
  test("the app limit matches the canonical source used to generate the W3 limit") {
    val source = requireNotNull(javaClass.getResourceAsStream("/change_commitment_limits.json"))
      .bufferedReader().use { it.readText() }
    val limit = requireNotNull(Regex(""""max_supported_window"\s*:\s*(\d+)""").find(source))
      .groupValues[1].toLong()
    ChangeCommitmentWindow.SUPPORTED_WINDOW_SIZE shouldBe limit
    val supported = ChangeCommitmentWindow(10, 10 + limit, 1)
    supported.supportedWindowSize shouldBe limit
    supported.isValid() shouldBe true
    supported.copy(rangeEnd = supported.rangeEnd + 1).isValid() shouldBe false
  }
})
