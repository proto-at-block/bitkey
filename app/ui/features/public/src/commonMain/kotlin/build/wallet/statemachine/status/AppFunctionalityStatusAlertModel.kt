package build.wallet.statemachine.status

import build.wallet.availability.AppFunctionalityStatus
import build.wallet.availability.BitcoinNetworkUnreachable
import build.wallet.availability.EmergencyExitMode
import build.wallet.availability.F8eUnreachable
import build.wallet.availability.InactiveApp
import build.wallet.availability.InternetUnreachable
import build.wallet.ui.model.alert.ButtonAlertModel

fun AppFunctionalityStatusAlertModel(
  status: AppFunctionalityStatus.LimitedFunctionality,
  onDismiss: () -> Unit,
) = ButtonAlertModel(
  title =
    when (status.cause) {
      is F8eUnreachable -> "Unable to reach Bitkey services"
      is InternetUnreachable -> "Offline"
      InactiveApp -> "Limited Functionality"
      EmergencyExitMode -> "Limited Functionality"
      is BitcoinNetworkUnreachable -> BITCOIN_NETWORK_UNREACHABLE_TITLE
    },
  subline =
    when (val cause = status.cause) {
      is F8eUnreachable -> "Some features may not be available"
      is InternetUnreachable -> "Some functionality may not be available until you’re connected to the internet."
      InactiveApp -> "Your wallet is active on another phone"
      EmergencyExitMode -> "Some functionality is disabled in Emergency Exit Mode."
      is BitcoinNetworkUnreachable -> cause.sheetSubline
    },
  onDismiss = onDismiss,
  primaryButtonText = "OK",
  onPrimaryButtonClick = onDismiss
)

const val BITCOIN_NETWORK_UNREACHABLE_TITLE = "Unable to reach the Bitcoin network"
