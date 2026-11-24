package build.wallet.statemachine.settings

import build.wallet.statemachine.core.AppSegment
import build.wallet.statemachine.core.childSegment

object SettingsAppSegment : AppSegment {
  override val id: String = "Settings"

  object Device : AppSegment by SettingsAppSegment.childSegment("Device")

  object Electrum : AppSegment by SettingsAppSegment.childSegment("Electrum")

  object AppKeyWallet : AppSegment by SettingsAppSegment.childSegment("AppKeyWallet")

  object CoinControl : AppSegment by SettingsAppSegment.childSegment("CoinControl")

  object Feedback : AppSegment by SettingsAppSegment.childSegment("Feedback")

  object PartnerCountry : AppSegment by SettingsAppSegment.childSegment("PartnerCountry")

  object CoinLabels : AppSegment by SettingsAppSegment.childSegment("CoinLabels")
}
