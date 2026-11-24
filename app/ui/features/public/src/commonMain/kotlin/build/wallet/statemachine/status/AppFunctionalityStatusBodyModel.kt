package build.wallet.statemachine.status

import build.wallet.analytics.events.screen.id.AppFunctionalityEventTrackerScreenId
import build.wallet.availability.*
import build.wallet.availability.FunctionalityFeatureStates.FeatureState.*
import build.wallet.compose.collections.immutableListOf
import build.wallet.statemachine.core.Icon
import build.wallet.statemachine.core.form.FormBodyModel
import build.wallet.statemachine.core.form.FormHeaderModel
import build.wallet.statemachine.core.form.FormMainContentModel
import build.wallet.ui.model.StandardClick
import build.wallet.ui.model.button.ButtonModel
import build.wallet.ui.model.button.ButtonModel.Size.Footer
import build.wallet.ui.model.button.ButtonModel.Treatment.Secondary
import build.wallet.ui.model.icon.IconImage
import build.wallet.ui.model.icon.IconModel
import build.wallet.ui.model.icon.IconSize
import build.wallet.ui.model.icon.IconTint
import build.wallet.ui.model.list.ListGroupModel
import build.wallet.ui.model.list.ListGroupStyle
import build.wallet.ui.model.list.ListItemAccessory
import build.wallet.ui.model.list.ListItemModel
import build.wallet.ui.model.toolbar.ToolbarAccessoryModel.IconAccessory.Companion.CloseAccessory
import build.wallet.ui.model.toolbar.ToolbarModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.datetime.Instant

data class AppFunctionalityStatusBodyModel(
  val status: AppFunctionalityStatus.LimitedFunctionality,
  val cause: ConnectivityCause,
  val dateFormatter: (Instant) -> String,
  val onClose: () -> Unit,
  val onEditServer: (() -> Unit)? = null,
  val onUseDefaultServer: (() -> Unit)? = null,
) : FormBodyModel(
    id = AppFunctionalityEventTrackerScreenId.APP_FUNCTIONALITY_STATUS,
    onBack = onClose,
    toolbar = ToolbarModel(leadingAccessory = CloseAccessory(onClose)),
    header = FormHeaderModel(
      icon = Icon.NetworkError,
      headline = when (cause) {
        is F8eUnreachable -> "We’re having trouble reaching Bitkey services."
        is InternetUnreachable -> "It looks like you’re offline."
        EmergencyExitMode -> "You're in Emergency Exit Mode."
        is BitcoinNetworkUnreachable -> when {
          cause.usingCustomServer -> "We can't reach the Bitcoin network through your server."
          else -> "We're having trouble reaching the Bitcoin network."
        }
      },
      subline = when (cause) {
        is F8eUnreachable -> "Some features may not be available:"
        is InternetUnreachable -> "Some functionality may not be available until you’re connected to the internet:"
        EmergencyExitMode -> "Some features may not be available."
        is BitcoinNetworkUnreachable -> cause.sheetSubline
      }
    ),
    mainContentList = immutableListOf(
      FormMainContentModel.ListGroup(
        listGroupModel = ListGroupModel(
          style = ListGroupStyle.CARD_GROUP,
          items = status.featureStates.listItemModels(
            dateFormatter = dateFormatter
          )
        )
      )
    ),
    primaryButton = onEditServer?.let {
      ButtonModel(text = "Edit server", size = Footer, onClick = StandardClick(it))
    },
    secondaryButton = onUseDefaultServer?.let {
      ButtonModel(
        text = "Use Bitkey's default server",
        treatment = Secondary,
        size = Footer,
        onClick = StandardClick(it)
      )
    }
  )

val BitcoinNetworkUnreachable.sheetSubline: String
  get() = when {
    usingCustomServer -> "Make sure your server is running, then try again. Your funds are safe."
    else ->
      "Your balance may be out of date until we reconnect. Your funds are safe."
  }

fun FunctionalityFeatureStates.listItemModels(
  dateFormatter: (Instant) -> String,
): ImmutableList<ListItemModel> {
  // first step: Create our list of ListItemModels and group them by their availability
  // this creates a map of "Available", "Unavailable", and "OutOfDate" to a list of ListItemModels
  val groupedByAvailability =
    listOf(
      receive.listItemModel("Receive", dateFormatter),
      fiatExchangeRates.listItemModel("Currency Rates", dateFormatter),
      send.listItemModel("Send", dateFormatter),
      mobilePay.listItemModel("Transfer without hardware", dateFormatter),
      customElectrumServer.listItemModel("Custom Electrum Server", dateFormatter),
      securityAndRecovery.listItemModel("Recover Lost Keys", dateFormatter)
    ).groupBy {
      when (it.secondaryText) {
        "Available" -> "Available"
        "Unavailable" -> "Unavailable"
        else -> "OutOfDate"
      }
    }

  // second step: Sort each list of ListItemModels by their title alphabetically
  val sortedGroups = groupedByAvailability.mapValues { (_, items) -> items.sortedBy { it.title } }

  // third step: Flatten the map of lists into a single list of ListItemModels and return it
  return sortedGroups.values.flatten().toImmutableList()
}

private fun FunctionalityFeatureStates.FeatureState.listItemModel(
  title: String,
  dateFormatter: (Instant) -> String,
): ListItemModel {
  fun listItemStatusAccessory(
    icon: Icon,
    iconTint: IconTint,
  ) = ListItemAccessory.IconAccessory(
    model =
      IconModel(
        iconImage = IconImage.LocalImage(icon),
        iconSize = IconSize.Small,
        iconTint = iconTint
      )
  )

  return ListItemModel(
    title = title,
    secondaryText =
      when (this) {
        is Available -> "Available"
        is Unavailable -> "Unavailable"
        is OutOfDate -> lastUpdated?.let { "Last updated: ${dateFormatter(it)}" }
      },
    trailingAccessory =
      when (this) {
        is Available -> listItemStatusAccessory(Icon.SmallIconCheckFilled, IconTint.Green)
        is Unavailable -> listItemStatusAccessory(Icon.MinusFilled, IconTint.Destructive)
        is OutOfDate -> listItemStatusAccessory(Icon.SmallIconWarningFilled, IconTint.OutOfDate)
      }
  )
}
