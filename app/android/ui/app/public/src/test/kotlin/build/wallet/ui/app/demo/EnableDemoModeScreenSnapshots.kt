package build.wallet.ui.app.demo

import androidx.compose.ui.Modifier
import bitkey.ui.screens.demo.EnableDemoModeBodyModel
import build.wallet.kotest.paparazzi.paparazziExtension
import io.kotest.core.spec.style.FunSpec

class EnableDemoModeScreenSnapshots :
  FunSpec({
    val paparazzi = paparazziExtension()

    test("demo mode disabled") {
      paparazzi.snapshot {
        EnableDemoModeBodyModel(
          onBack = {},
          switchIsChecked = false,
          disableAlertModel = null,
          onSwitchCheckedChange = {}
        ).render(Modifier)
      }
    }

    test("demo mode disabled with custom electrum server entry point") {
      paparazzi.snapshot {
        EnableDemoModeBodyModel(
          onBack = {},
          switchIsChecked = false,
          disableAlertModel = null,
          onSwitchCheckedChange = {},
          onCustomElectrumServerClick = {}
        ).render(Modifier)
      }
    }
  })
