package build.wallet.ui.app.lock

import androidx.compose.foundation.layout.union
import build.wallet.ui.components.layout.bottomBar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import bitkey.ui.framework_public.generated.resources.Res
import bitkey.ui.framework_public.generated.resources.bitkey_icon_mark
import build.wallet.statemachine.core.SplashLockModel
import build.wallet.ui.components.button.Button
import build.wallet.ui.components.icon.Icon
import build.wallet.ui.components.label.Label
import build.wallet.ui.components.label.LabelTreatment
import build.wallet.ui.components.layout.AdaptiveLayout
import build.wallet.ui.components.layout.LayoutWidthClass
import build.wallet.ui.components.layout.TwoPaneRow
import build.wallet.ui.components.layout.layoutWidthClass
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.theme.LocalTheme
import build.wallet.ui.theme.Theme
import build.wallet.ui.theme.WalletTheme
import build.wallet.ui.tokens.LabelType
import org.jetbrains.compose.resources.painterResource

@Composable
fun SplashLockScreen(
  modifier: Modifier = Modifier,
  model: SplashLockModel,
) {
  BoxWithConstraints(
    modifier = modifier
      .background(Color.Black)
      .fillMaxSize()
  ) {
    if (layoutWidthClass == LayoutWidthClass.Expanded) {
      SplashLockTwoPane(model)
    } else {
      SplashLockSingleColumn(model)
    }
  }
}

@Composable
private fun SplashLockSingleColumn(model: SplashLockModel) {
  Column(
    modifier = Modifier
      .padding(horizontal = 20.dp)
      .systemBarsPadding()
      .fillMaxSize(),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    SplashLockLogo()
    Column(
      modifier =
        Modifier
          .verticalScroll(rememberScrollState())
          .weight(1F),
      verticalArrangement = Arrangement.Center,
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      SplashLockIllustration()
    }
    Spacer(Modifier.height(24.dp))
    SplashLockUnlockButton(modifier = Modifier.padding(horizontal = 4.dp), model = model)
    Spacer(Modifier.height(28.dp))
  }
}

/**
 * Expanded-window version: the lock illustration centered in the left pane, and the logo at the
 * top of the right pane with the unlock button at its bottom.
 */
@Composable
private fun SplashLockTwoPane(model: SplashLockModel) {
  TwoPaneRow(
    // Vertical only: the side status bar inset is already applied by StatusBarGutter, and padding
    // it again here narrows the panes and pulls them off the fold.
    modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top).union(WindowInsets.bottomBar)),
    start = {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        SplashLockIllustration()
      }
    },
    end = {
      Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        SplashLockLogo()
        Spacer(Modifier.weight(1f))
        SplashLockUnlockButton(model = model)
        Spacer(Modifier.height(AdaptiveLayout.FooterBottomPadding))
      }
    }
  )
}

@Composable
private fun SplashLockLogo() {
  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(top = 40.dp)
  ) {
    androidx.compose.foundation.Image(
      modifier = Modifier
        .align(Alignment.TopCenter)
        .size(48.dp),
      painter = painterResource(Res.drawable.bitkey_icon_mark),
      contentDescription = "Bitkey Icon Mark",
      colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(SplashLockTint)
    )
  }
}

@Suppress("MultipleEmitters")
@Composable
private fun SplashLockIllustration() {
  Icon(
    modifier = Modifier.size(80.dp),
    icon = build.wallet.statemachine.core.Icon.DotSecurity,
    size = IconSize.XLarge,
    color = SplashLockTint
  )
  Spacer(modifier = Modifier.height(8.dp))
  Label(
    text = "Locked",
    type = LabelType.Body3Mono,
    color = SplashLockTint,
    treatment = LabelTreatment.Unspecified,
    alignment = TextAlign.Center
  )
}

@Composable
private fun SplashLockUnlockButton(
  model: SplashLockModel,
  modifier: Modifier = Modifier,
) {
  CompositionLocalProvider(LocalTheme provides Theme.DARK) {
    WalletTheme {
      Button(
        modifier = modifier,
        model = model.unlockButtonModel
      )
    }
  }
}

private val SplashLockTint = Color(0xFF808080)
