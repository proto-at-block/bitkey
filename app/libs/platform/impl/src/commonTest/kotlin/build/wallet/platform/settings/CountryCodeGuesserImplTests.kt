package build.wallet.platform.settings

import build.wallet.time.ClockFake
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class CountryCodeGuesserImplTests : FunSpec({
  val localeCountryCodeProvider = LocaleCountryCodeProviderMock()
  val telephonyCountryCodeProvider = TelephonyCountryCodeProviderMock()
  val clock = ClockFake()
  lateinit var guesser: CountryCodeGuesserImpl

  beforeTest {
    clock.reset()
    localeCountryCodeProvider.mockCountryCode = "US"
    telephonyCountryCodeProvider.mockCountryCode = ""
    guesser = CountryCodeGuesserImpl(
      localeCountryCodeProvider = localeCountryCodeProvider,
      telephonyCountryCodeProvider = telephonyCountryCodeProvider,
      clock = clock
    )
  }

  test("Guesser uses telephony over locale") {
    localeCountryCodeProvider.mockCountryCode = "LOCALE-CODE"
    telephonyCountryCodeProvider.mockCountryCode = "TELEPHONY-CODE"
    guesser.countryCode().shouldBe("TELEPHONY-CODE")
  }

  test("Guesser uses locale when telephony is empty") {
    localeCountryCodeProvider.mockCountryCode = "LOCALE-CODE"
    telephonyCountryCodeProvider.mockCountryCode = ""
    guesser.countryCode().shouldBe("LOCALE-CODE")
  }

  test("a SIM change is picked up at cache expiry without recreating the guesser") {
    telephonyCountryCodeProvider.mockCountryCode = "SG"
    guesser.countryCode().shouldBe("SG")
    telephonyCountryCodeProvider.mockCountryCode = "GB"
    clock.advanceBy(5.minutes - 1.seconds)
    guesser.countryCode().shouldBe("SG")
    clock.advanceBy(1.seconds)
    guesser.countryCode().shouldBe("GB")
  }

  test("frequent reads do not extend the lifetime of a stale country") {
    telephonyCountryCodeProvider.mockCountryCode = "SG"
    guesser.countryCode().shouldBe("SG")
    telephonyCountryCodeProvider.mockCountryCode = "GB"
    repeat(4) {
      clock.advanceBy(1.minutes)
      guesser.countryCode().shouldBe("SG")
    }
    clock.advanceBy(1.minutes)
    guesser.countryCode().shouldBe("GB")
  }

  test("locale changes are picked up after expiry when there is no SIM country") {
    guesser.countryCode().shouldBe("US")
    localeCountryCodeProvider.mockCountryCode = "FR"
    clock.advanceBy(5.minutes)
    guesser.countryCode().shouldBe("FR")
  }

  test("an empty cached guess recovers when a SIM becomes available") {
    localeCountryCodeProvider.mockCountryCode = ""
    guesser.countryCode().shouldBe("")
    telephonyCountryCodeProvider.mockCountryCode = "GB"
    guesser.countryCode().shouldBe("")
    clock.advanceBy(5.minutes)
    guesser.countryCode().shouldBe("GB")
  }

  test("moving the clock backwards refreshes instead of extending a stale cache") {
    telephonyCountryCodeProvider.mockCountryCode = "SG"
    guesser.countryCode().shouldBe("SG")
    telephonyCountryCodeProvider.mockCountryCode = "GB"
    clock.advanceBy(-1.minutes)
    guesser.countryCode().shouldBe("GB")
  }
})
