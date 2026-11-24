package build.wallet.ui.components.screen

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import bitkey.account.HardwareType
import bitkey.ui.screens.securityhub.SecurityHubBodyModel
import build.wallet.statemachine.account.ChooseAccountAccessModel
import build.wallet.statemachine.account.create.full.hardware.PairNewHardwareBodyModel
import build.wallet.statemachine.account.create.full.hardware.PairNewHardwareBodyModel.HeroImageContent
import build.wallet.statemachine.core.BodyModel
import build.wallet.statemachine.core.ScreenPresentationStyle
import build.wallet.statemachine.core.ScreenPresentationStyle.*
import build.wallet.statemachine.core.SplashBodyModel
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.fwup.FwupNfcBodyModel
import build.wallet.statemachine.limit.picker.SpendingLimitPickerModel
import build.wallet.statemachine.moneyhome.MoneyHomeBodyModel
import build.wallet.statemachine.nfc.FwupInstructionsBodyModel
import build.wallet.statemachine.nfc.NfcBodyModel
import build.wallet.statemachine.partnerships.purchase.CustomAmountBodyModel
import build.wallet.statemachine.receive.AddressQrCodeBodyModel
import build.wallet.statemachine.send.DynamicIslandQrScannerPortalBodyModel
import build.wallet.statemachine.send.TransferAmountBodyModel
import build.wallet.statemachine.send.signtransaction.SignTransactionNfcBodyModel
import build.wallet.statemachine.settings.SettingsBodyModel
import build.wallet.ui.app.qrcode.QrScannerPortalOrigin
import build.wallet.ui.theme.LocalTheme
import build.wallet.ui.theme.Theme
import build.wallet.ui.theme.Theme.LIGHT
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.backgroundColor
import build.wallet.ui.tokens.subtleBackgroundColor

// These body models are sometimes presented as full screen, but they have toolbars,
// so they need system bar padding to their toolbar.
private val bodyModelsRequiringPadding = setOf(
  AddressQrCodeBodyModel::class,
  TransferAmountBodyModel::class,
  CustomAmountBodyModel::class
)

private val presentationStylesWithoutPadding = setOf(
  RootFullScreen,
  FullScreen,
  ModalFullScreen
)

private fun doesScreenRequirePadding(
  bodyModel: BodyModel,
  presentationStyle: ScreenPresentationStyle,
): Boolean {
  return bodyModel.screenStyle.requiresSystemBarsPadding ||
    bodyModel::class in bodyModelsRequiringPadding ||
    presentationStyle !in presentationStylesWithoutPadding ||
    FormBodyModel::class.isInstance(bodyModel)
}

private fun isAmountEntryBodyModel(bodyModel: BodyModel): Boolean {
  return bodyModel is TransferAmountBodyModel ||
    bodyModel is CustomAmountBodyModel ||
    bodyModel is SpendingLimitPickerModel
}

internal fun usesBlackFullscreenBackground(
  bodyModel: BodyModel,
): Boolean {
  return bodyModel.screenStyle.usesBlackFullscreenBackground ||
    (bodyModel is ChooseAccountAccessModel) ||
    bodyModel is PairNewHardwareBodyModel ||
    bodyModel is NfcBodyModel
}

/**
 * Screens that run under a side status bar (the iPhone Duo) instead of beside it: full-screen
 * media, so it centers on the whole screen, and cards that run to the window's edge (see
 * [extendsCardUnderSideStatusBar]). These screens keep their own controls clear of it. See
 * [build.wallet.ui.app.StatusBarGutter].
 */
internal fun drawsUnderSideStatusBar(bodyModel: BodyModel): Boolean =
  bodyModel is ChooseAccountAccessModel ||
    bodyModel is SplashBodyModel ||
    // Send's QR scanner grows out of the vertical bar's scan button, under the status bar.
    (
      bodyModel is DynamicIslandQrScannerPortalBodyModel &&
        bodyModel.origin == QrScannerPortalOrigin.VerticalBarButton
    ) ||
    extendsCardUnderSideStatusBar(bodyModel)

/**
 * Screens whose card (and status banner) run under a side status bar to the window's edge, while
 * their content keeps clear of it: the tabs that show the home status banner. Money Home's Getting
 * Started tiles scroll in from where the status bar begins.
 */
internal fun extendsCardUnderSideStatusBar(bodyModel: BodyModel): Boolean =
  bodyModel is MoneyHomeBodyModel ||
    bodyModel is SettingsBodyModel ||
    bodyModel is SecurityHubBodyModel

/**
 * NFC screens the app draws itself on iOS instead of Apple's NFC sheet, as in firmware updates,
 * and the W3 firmware update instructions before them. They follow the system's light or dark
 * appearance (see FwupSystemThemedContent) rather than the theme their screen model asks for.
 */
internal fun followsSystemThemeOnIos(bodyModel: BodyModel): Boolean =
  (bodyModel is FwupInstructionsBodyModel && bodyModel.hardwareType == HardwareType.W3) ||
    (bodyModel is NfcBodyModel && !bodyModel.showNativeSheetOnIos) ||
    (bodyModel is FwupNfcBodyModel && !bodyModel.showNativeSheetOnIos) ||
    (bodyModel is SignTransactionNfcBodyModel && !bodyModel.showNativeSheetOnIos)

/**
 * Screens that [usesBlackFullscreenBackground] counts as black but that paint the theme background:
 * Create Your Wallet's hero image, and the screens that [followsSystemThemeOnIos].
 */
private fun paintsThemeBackground(bodyModel: BodyModel): Boolean =
  (
    bodyModel is PairNewHardwareBodyModel &&
      bodyModel.heroImageContent == HeroImageContent.BuildHardwareDescriptor
  ) ||
    followsSystemThemeOnIos(bodyModel)

/**
 * The background [bodyModel] paints in [theme]. For chrome outside the screen that should blend
 * with it, like the side status bar strip, which only iPhone Duo has.
 */
internal fun screenBackgroundColor(
  bodyModel: BodyModel,
  theme: Theme,
): Color {
  return when {
    bodyModel.screenStyle.usesThemeBackgroundForScreenContainer -> theme.backgroundColor()
    paintsThemeBackground(bodyModel) -> theme.backgroundColor()
    usesBlackFullscreenBackground(bodyModel = bodyModel) -> Color.Black
    isAmountEntryBodyModel(bodyModel) -> theme.subtleBackgroundColor()
    else -> theme.backgroundColor()
  }
}

/**
 * Describes style of the system UI components.
 *
 * @param useDarkSystemBarIcons whether to use dark icons for the system bars.
 * @param addSystemBarsPadding whether to add system bars padding to the screen.
 */
data class ScreenStyle(
  val useDarkSystemBarIcons: Boolean,
  val addSystemBarsPadding: Boolean,
  val statusBarColor: Color,
  val screenBackgroundColor: Color,
)

/**
 * Construct [ScreenStyle] based on given [colorMode] and [presentationStyle].
 */
@Composable
internal fun screenStyle(
  bodyModel: BodyModel,
  presentationStyle: ScreenPresentationStyle,
  hasStatusBanner: Boolean = false,
): ScreenStyle {
  val theme = LocalTheme.current
  val amountEntryBackgroundColor =
    if (isAmountEntryBodyModel(bodyModel)) {
      WalletTheme.colors.subtleBackground
    } else {
      WalletTheme.colors.background
    }
  val statusBarColor = when {
    usesBlackFullscreenBackground(
      bodyModel = bodyModel
    ) -> Color.Black
    bodyModel is SecurityHubBodyModel && bodyModel.isOffline -> WalletTheme.colors.background
    bodyModel is SecurityHubBodyModel -> WalletTheme.colors.background
    isAmountEntryBodyModel(bodyModel) -> amountEntryBackgroundColor
    else -> WalletTheme.colors.background
  }

  val screenBackgroundColor = when {
    bodyModel.screenStyle.usesThemeBackgroundForScreenContainer -> WalletTheme.colors.background
    usesBlackFullscreenBackground(
      bodyModel = bodyModel
    ) -> Color.Black
    isAmountEntryBodyModel(bodyModel) -> amountEntryBackgroundColor
    else -> WalletTheme.colors.background
  }

  // When there's a status banner in light mode, the banner has a dark
  // (inverse) background, so the status bar icons should be light to contrast it.
  val hasDarkBanner = hasStatusBanner && theme == LIGHT

  return ScreenStyle(
    useDarkSystemBarIcons =
      theme == LIGHT && !hasDarkBanner && !usesBlackFullscreenBackground(bodyModel),
    addSystemBarsPadding = doesScreenRequirePadding(bodyModel, presentationStyle),
    statusBarColor = statusBarColor,
    screenBackgroundColor = screenBackgroundColor
  )
}
