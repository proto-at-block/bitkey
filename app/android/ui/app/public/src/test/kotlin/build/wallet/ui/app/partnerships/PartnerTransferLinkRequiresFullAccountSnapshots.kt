package build.wallet.ui.app.partnerships

import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.statemachine.partnerships.transferlink.PartnerTransferLinkRequiresFullAccountBodyModel
import build.wallet.ui.app.core.form.FormScreen
import io.kotest.core.spec.style.FunSpec

class PartnerTransferLinkRequiresFullAccountSnapshots : FunSpec({
  val paparazzi = paparazziExtension()

  test("requires full account") {
    paparazzi.snapshot {
      FormScreen(model = PartnerTransferLinkRequiresFullAccountBodyModel(onDismiss = {}))
    }
  }
})
