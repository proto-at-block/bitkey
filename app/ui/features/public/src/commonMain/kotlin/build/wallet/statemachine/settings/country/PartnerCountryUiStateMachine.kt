package build.wallet.statemachine.settings.country

import build.wallet.statemachine.core.ScreenModel
import build.wallet.statemachine.core.StateMachine

interface PartnerCountryUiStateMachine : StateMachine<PartnerCountryProps, ScreenModel>

data class PartnerCountryProps(val onBack: () -> Unit)
