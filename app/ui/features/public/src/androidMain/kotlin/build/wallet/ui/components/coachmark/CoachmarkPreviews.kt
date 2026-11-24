package build.wallet.ui.components.coachmark

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import build.wallet.statemachine.moneyhome.full.coachmarks.Bip177CoachmarkModel
import build.wallet.statemachine.moneyhome.full.coachmarks.PrivateWalletHomeCoachmarkModel
import build.wallet.ui.tooling.PreviewWalletTheme

@Preview(name = "Private Wallet Home Coachmark")
@Composable
fun PrivateWalletHomeCoachmarkPreview() {
  PreviewWalletTheme {
    Coachmark(
      model = PrivateWalletHomeCoachmarkModel(
        onDismiss = {},
        onGoToPrivateWalletMigration = {}
      )
    )
  }
}

@Preview(name = "BIP177 Coachmark")
@Composable
fun Bip177CoachmarkPreview() {
  PreviewWalletTheme {
    Coachmark(
      model = Bip177CoachmarkModel(onDismiss = {})
    )
  }
}
