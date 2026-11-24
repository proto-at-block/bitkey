package build.wallet.bitcoin.wallet

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec

class CoinSelectionStrategyTests : FunSpec({
  test("manual selection requires at least one outpoint") {
    shouldThrow<IllegalArgumentException> {
      CoinSelectionStrategy.ManuallySelected(emptySet())
    }
  }
})
