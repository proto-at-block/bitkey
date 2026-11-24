package build.wallet.ui.app.receive

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import app.cash.paparazzi.DeviceConfig
import build.wallet.kotest.paparazzi.IPHONE_DUO_FOLDED
import build.wallet.kotest.paparazzi.IPHONE_DUO_UNFOLDED
import build.wallet.kotest.paparazzi.paparazziExtension
import build.wallet.partnerships.PartnerId
import build.wallet.partnerships.PartnerInfo
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.qr.QrCodeModel
import build.wallet.statemachine.qr.QrCodeState
import build.wallet.statemachine.qr.toQrMatrix
import build.wallet.statemachine.receive.AddressQrCodeBodyModel
import build.wallet.ui.app.LocalVerticalBarHost
import build.wallet.ui.app.VerticalBarHost
import build.wallet.ui.app.moneyhome.receive.AddressQrCodeScreen
import build.wallet.ui.components.qr.QrCode
import build.wallet.ui.theme.WalletTheme
import io.kotest.core.spec.style.FunSpec
import kotlinx.collections.immutable.toImmutableList

class AddressQrCodeScreenSnapshots : FunSpec({
  val paparazzi = paparazziExtension()

  test("qr code") {
    val matrix = "Hello World!".repeat(10).toQrMatrix().value
    paparazzi.snapshot {
      Box(modifier = Modifier.background(WalletTheme.colors.background)) {
        QrCode(matrix = matrix)
      }
    }
  }

  test("qr code screen") {
    val address = "bc1q42lja79elem0anu8q8s3h2n687re9jax556pcc"
    val matrix = QrCodeModel(data = "bitcoin:$address").data.toQrMatrix().value
    paparazzi.snapshot {
      AddressQrCodeScreen(
        model = AddressQrCodeBodyModel(
          onBack = {},
          onRefreshClick = {},
          content =
            AddressQrCodeBodyModel.Content.QrCode(
              address = address,
              qrCodeState = QrCodeState.Success(matrix),
              copyButtonIcon = Icon.Copy,
              copyButtonLabelText = "Copy",
              onCopyClick = {},
              onPartnerClick = {},
              onShareClick = {}
            )
        )
      )
    }
  }

  test("qr code screen with partners") {
    val address = "bc1q42lja79elem0anu8q8s3h2n687re9jax556pcc"
    val matrix = QrCodeModel(data = "bitcoin:$address").data.toQrMatrix().value
    paparazzi.snapshot {
      AddressQrCodeScreen(
        model = AddressQrCodeBodyModel(
          onBack = {},
          onRefreshClick = {},
          content =
            AddressQrCodeBodyModel.Content.QrCode(
              address = address,
              qrCodeState = QrCodeState.Success(matrix),
              copyButtonIcon = Icon.Copy,
              copyButtonLabelText = "Copy",
              onCopyClick = {},
              onShareClick = {},
              onPartnerClick = {},
              partners = listOf(
                PartnerInfo(
                  null,
                  null,
                  "Robinhood",
                  PartnerId("Robinhood")
                ),
                PartnerInfo(
                  null,
                  null,
                  "Moonpay",
                  PartnerId("Moonpay")
                ),
                PartnerInfo(
                  null,
                  null,
                  "Cash App",
                  PartnerId("Cash App")
                )
              ).toImmutableList()
            )
        )
      )
    }
  }

  test("qr code screen w3 with verify button") {
    val address = "bc1q42lja79elem0anu8q8s3h2n687re9jax556pcc"
    val matrix = QrCodeModel(data = "bitcoin:$address").data.toQrMatrix().value
    paparazzi.snapshot {
      AddressQrCodeScreen(
        model = AddressQrCodeBodyModel(
          onBack = {},
          onRefreshClick = {},
          content =
            AddressQrCodeBodyModel.Content.QrCode(
              address = address,
              qrCodeState = QrCodeState.Success(matrix),
              copyButtonIcon = Icon.Copy,
              copyButtonLabelText = "Copy",
              onCopyClick = {},
              onPartnerClick = {},
              onShareClick = {},
              onVerifyClick = {}
            )
        )
      )
    }
  }

  test("qr code screen unfolded w3 with hidden address") {
    // Unfolded iPhone Duo: wide viewport uses the side-by-side layout and must still
    // honor hideAddressByDefault.
    val address = "bc1q42lja79elem0anu8q8s3h2n687re9jax556pcc"
    val matrix = QrCodeModel(data = "bitcoin:$address").data.toQrMatrix().value
    paparazzi.snapshot(deviceConfig = DeviceConfig.IPHONE_DUO_UNFOLDED) {
      AddressQrCodeScreen(
        model = AddressQrCodeBodyModel(
          onBack = {},
          onRefreshClick = {},
          content =
            AddressQrCodeBodyModel.Content.QrCode(
              address = address,
              qrCodeState = QrCodeState.Success(matrix),
              copyButtonIcon = Icon.Copy,
              copyButtonLabelText = "Copy",
              onCopyClick = {},
              onPartnerClick = {},
              onShareClick = {},
              onVerifyClick = {},
              hideAddressByDefault = true
            )
        )
      )
    }
  }

  test("qr code screen folded iPhone Duo with partners") {
    // Share and the partners are in the vertical bar, so the content has no buttons.
    val model = duoModel()
    paparazzi.snapshot(deviceConfig = DeviceConfig.IPHONE_DUO_FOLDED) {
      WithVerticalBar {
        AddressQrCodeScreen(model = model)
      }
    }
  }

  test("qr code screen unfolded iPhone Duo with partners") {
    // The title is above the QR code, and the address sits level with the bottom of the QR code.
    val model = duoModel()
    paparazzi.snapshot(deviceConfig = DeviceConfig.IPHONE_DUO_UNFOLDED) {
      WithVerticalBar {
        AddressQrCodeScreen(model = model)
      }
    }
  }

  test("qr code screen unfolded with partners and no vertical bar") {
    // A wide window without a vertical bar (such as an Android tablet) keeps the share and
    // partner buttons, above the address.
    val model = duoModel()
    paparazzi.snapshot(deviceConfig = DeviceConfig.IPHONE_DUO_UNFOLDED) {
      AddressQrCodeScreen(model = model)
    }
  }

  test("qr code screen loading") {
    paparazzi.snapshot {
      AddressQrCodeScreen(
        model = AddressQrCodeBodyModel(
          onBack = {},
          onRefreshClick = {},
          content =
            AddressQrCodeBodyModel.Content.QrCode(
              address = null,
              qrCodeState = QrCodeState.Loading,
              copyButtonIcon = Icon.Copy,
              copyButtonLabelText = "Copy",
              onCopyClick = {},
              onPartnerClick = {},
              onShareClick = {}
            )
        )
      )
    }
  }

  test("qr code screen with error") {
    paparazzi.snapshot {
      AddressQrCodeScreen(
        model = AddressQrCodeBodyModel(
          onBack = {},
          onRefreshClick = {},
          content =
            AddressQrCodeBodyModel.Content.Error(
              title = "We couldn’t create an address",
              subline = "We are looking into this. Please try again later."
            )
        )
      )
    }
  }

  test("qr code screen with qr error") {
    paparazzi.snapshot {
      val address = "bc1q42lja79elem0anu8q8s3h2n687re9jax556pcc"
      AddressQrCodeScreen(
        model = AddressQrCodeBodyModel(
          onBack = {},
          onRefreshClick = {},
          content =
            AddressQrCodeBodyModel.Content.QrCode(
              address = address,
              qrCodeState = QrCodeState.Error,
              copyButtonIcon = Icon.Copy,
              copyButtonLabelText = "Copy",
              onCopyClick = {},
              onPartnerClick = {},
              onShareClick = {}
            )
        )
      )
    }
  }
})

/** The system's vertical bar, showing, as beside the iPhone Duo's side status bar. */
@Composable
private fun WithVerticalBar(content: @Composable () -> Unit) {
  val host = remember { VerticalBarHost(onContentChanged = {}).apply { isAvailable = true } }
  CompositionLocalProvider(LocalVerticalBarHost provides host, content = content)
}

private suspend fun duoModel(): AddressQrCodeBodyModel {
  val address = "bc1q42lja79elem0anu8q8s3h2n687re9jax556pcc"
  val matrix = QrCodeModel(data = "bitcoin:$address").data.toQrMatrix().value
  return AddressQrCodeBodyModel(
    onBack = {},
    onRefreshClick = {},
    content =
      AddressQrCodeBodyModel.Content.QrCode(
        address = address,
        qrCodeState = QrCodeState.Success(matrix),
        copyButtonIcon = Icon.Copy,
        copyButtonLabelText = "Copy",
        onCopyClick = {},
        onPartnerClick = {},
        onShareClick = {},
        onVerifyClick = {},
        hideAddressByDefault = true,
        partners = listOf(
          PartnerInfo(null, null, "Cash App", PartnerId("Cash App")),
          PartnerInfo(null, null, "Coinbase", PartnerId("Coinbase"))
        ).toImmutableList()
      )
  )
}
