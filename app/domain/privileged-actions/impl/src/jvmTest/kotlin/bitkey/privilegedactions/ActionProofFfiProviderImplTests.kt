package bitkey.privilegedactions

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import uniffi.actionproof.Action
import uniffi.actionproof.ContextBindingPair

class ActionProofFfiProviderImplTests : FunSpec({
  test("vendored library builds a change commitment payload") {
    val root = "ab".repeat(32)
    val tokenBinding = "cd".repeat(32)
    val payload = ActionProofFfiProviderImpl().buildPayload(
      action = Action.REGISTER_CHANGE_COMMITMENT,
      value = null,
      bindings = listOf(
        ContextBindingPair("eid", "keyset"),
        ContextBindingPair("lv", "1"),
        ContextBindingPair("n", "0f"),
        ContextBindingPair("range", "0..1"),
        ContextBindingPair("root", root),
        ContextBindingPair("tb", tokenBinding)
      )
    )

    payload.map { it.toByte() }.toByteArray().decodeToString().shouldBe(
      "ACTIONPROOF\u001f1\u001fRegisterChangeCommitment\u001f\u001f" +
        "eid=keyset,lv=1,n=0f,range=0..1,root=$root,tb=$tokenBinding"
    )
  }
})
