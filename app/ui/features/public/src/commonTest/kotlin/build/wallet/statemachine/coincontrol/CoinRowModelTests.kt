package build.wallet.statemachine.coincontrol

import build.wallet.statemachine.core.Icon
import build.wallet.ui.model.icon.IconImage
import build.wallet.ui.model.list.ListItemAccessory
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.collections.immutable.persistentListOf

class CoinRowModelTests : FunSpec({
  test("only the row handles taps, so one tap toggles a coin once") {
    var toggles = 0
    val listItem = coinRow(isSelected = false, isEnabled = true, onToggle = { toggles++ })
      .toListItemModel()

    listItem.leadingAccessory.shouldBeInstanceOf<ListItemAccessory.IconAccessory>()
      .onClick.shouldBeNull()
    listItem.trailingAccessory.shouldBeNull()

    listItem.onClick.shouldNotBeNull().invoke()
    toggles.shouldBe(1)
  }

  test("the check circle shows whether the coin is selected") {
    fun iconFor(isSelected: Boolean) =
      coinRow(isSelected = isSelected, isEnabled = true, onToggle = {})
        .toListItemModel()
        .leadingAccessory
        .shouldBeInstanceOf<ListItemAccessory.IconAccessory>()
        .model.iconImage

    iconFor(isSelected = true).shouldBe(IconImage.LocalImage(Icon.SmallIconCheckFilled))
    iconFor(isSelected = false).shouldBe(IconImage.LocalImage(Icon.CircleStroked))
  }

  test("a selectable row is announced as a checkbox in its selection state") {
    coinRow(isSelected = true, isEnabled = true, onToggle = {}).toListItemModel()
      .checked.shouldBe(true)
    coinRow(isSelected = false, isEnabled = true, onToggle = {}).toListItemModel()
      .checked.shouldBe(false)
    coinRow(isSelected = false, isEnabled = false, onToggle = {}).toListItemModel()
      .checked.shouldBe(false)
  }

  test("a locked coin shows a lock instead of the check circle and a locked tag") {
    val listItem = coinRow(isSelected = false, isEnabled = false, onToggle = {})
      .toListItemModel()

    listItem.leadingAccessory
      .shouldBeInstanceOf<ListItemAccessory.IconAccessory>()
      .model.iconImage
      .shouldBe(IconImage.LocalImage(Icon.Lock))
    listItem.coachmarkLabel.shouldNotBeNull().text.shouldBe("LOCKED")
  }

  test("an unlocked coin has no locked tag") {
    coinRow(isSelected = false, isEnabled = true, onToggle = {})
      .toListItemModel()
      .coachmarkLabel
      .shouldBeNull()
  }

  test("with details, the row opens them and a labeled checkbox selects the coin") {
    var toggles = 0
    var detailsOpened = 0
    val listItem = coinRow(isSelected = true, isEnabled = true, onToggle = { toggles++ })
      .copy(onShowDetails = { detailsOpened++ })
      .toListItemModel()

    listItem.checked.shouldBeNull()
    listItem.onClick.shouldNotBeNull().invoke()
    detailsOpened.shouldBe(1)

    val checkbox = listItem.leadingAccessory
      .shouldBeInstanceOf<ListItemAccessory.CheckboxAccessory>()
    checkbox.isChecked.shouldBe(true)
    checkbox.accessibilityLabel.shouldBe("Select bc1q...7m2x")
    checkbox.onClick()
    toggles.shouldBe(1)
  }

  test("a coin that can't be selected is disabled and ignores taps") {
    val listItem = coinRow(isSelected = false, isEnabled = false, onToggle = { error("toggled") })
      .toListItemModel()

    listItem.enabled.shouldBe(false)
    listItem.onClick.shouldBeNull()
  }

  test("the row is titled by the address, with the date under it") {
    val listItem = coinRow(isSelected = false, isEnabled = true, onToggle = {}).toListItemModel()

    listItem.title.shouldBe("bc1q...7m2x")
    listItem.secondaryText.shouldBe("Oct 28 at 10:11 am")
  }

  test("labels show in capitals on their own line under the date") {
    coinRow(isSelected = false, isEnabled = true, onToggle = {})
      .copy(labelNames = persistentListOf("Savings", "Non-KYC"))
      .toListItemModel()
      .secondaryText
      .shouldBe("Oct 28 at 10:11 am\nSAVINGS · NON-KYC")
  }

  test("the fiat amount shows with the bitcoin amount under it") {
    val listItem = coinRow(isSelected = false, isEnabled = true, onToggle = {})
      .copy(amountText = "$10.00", secondaryAmountText = "₿10,000")
      .toListItemModel()

    listItem.sideText.shouldBe("$10.00")
    listItem.secondarySideText.shouldBe("₿10,000")
  }

  test("a row without selection shows the bitcoin avatar and handles taps itself") {
    var clicks = 0
    val listItem = coinRow(isSelected = false, isEnabled = true, onToggle = {})
      .copy(selection = null, onClick = { clicks++ })
      .toListItemModel()

    listItem.leadingAccessory.shouldBeInstanceOf<ListItemAccessory.CircularIconAccessory>()
    listItem.checked.shouldBeNull()
    listItem.enabled.shouldBe(true)
    listItem.onClick.shouldNotBeNull().invoke()
    clicks.shouldBe(1)
  }
})

private fun coinRow(
  isSelected: Boolean,
  isEnabled: Boolean,
  onToggle: () -> Unit,
) = CoinRowModel(
  id = "c:0",
  titleText = "bc1q...7m2x",
  detailText = "Oct 28 at 10:11 am",
  amountText = "₿10,000",
  isFrozen = !isEnabled,
  selection = CoinRowSelectionModel(
    isSelected = isSelected,
    isEnabled = isEnabled,
    onToggle = onToggle
  )
)
