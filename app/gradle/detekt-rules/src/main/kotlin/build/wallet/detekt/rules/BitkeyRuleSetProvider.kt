package build.wallet.detekt.rules

import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider

class BitkeyRuleSetProvider : RuleSetProvider {
  // Keep in sync with the rule set id in detekt config.
  override val ruleSetId = RuleSetId("bitkey")

  override fun instance(): RuleSet =
    RuleSet(
      ruleSetId,
      listOf(
        ::MissingFeatureFlagInList,
        ::NoFocusedKotestTests,
        ::NoKotlinResult,
        ::NoServiceImportInDao,
        ::NoUnrememberedCollectAsState,
        ::RedundantStartupWithForegroundEvent
      )
    )
}
