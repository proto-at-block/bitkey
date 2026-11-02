package build.wallet.money.exchange

import build.wallet.money.currency.Currency
import build.wallet.money.currency.code.IsoCurrencyTextCode
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.onSuccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlin.time.Duration

class ExchangeRateServiceFake(private val clock: Clock = Clock.System) : ExchangeRateService {
  private val initialRates = listOf(
    ExchangeRate(
      fromCurrency = IsoCurrencyTextCode("BTC"),
      toCurrency = IsoCurrencyTextCode("USD"),
      rate = 33333.0,
      timeRetrieved = clock.now()
    )
  )

  override val exchangeRates = MutableStateFlow(initialRates)

  /** Controls what [syncRates] returns. Default is success with initial rates. */
  var syncRatesResult: Result<List<ExchangeRate>, Error> = Ok(initialRates)

  /**
   * When set, [syncRates] suspends until this completes, letting tests deterministically
   * observe state before synced rates are published.
   */
  var syncRatesGate: CompletableDeferred<Unit>? = null

  override fun mostRecentRatesSinceDurationForCurrency(
    duration: Duration,
    currency: Currency,
  ): List<ExchangeRate>? {
    val instant = exchangeRates.value.timeRetrievedForCurrency(currency)
    return when {
      // if rates are older than duration or we cant find any for our fiat currency, we don't
      // use them
      instant == null || instant <= clock.now() - duration -> null
      else -> exchangeRates.value
    }
  }

  override suspend fun syncRates(): Result<List<ExchangeRate>, Error> {
    syncRatesGate?.await()
    return syncRatesResult.onSuccess { rates ->
      exchangeRates.value = rates
    }
  }

  override suspend fun clearRates() {
    exchangeRates.value = emptyList()
  }

  fun reset() {
    exchangeRates.value = initialRates
    syncRatesResult = Ok(initialRates)
    syncRatesGate = null
  }

  private fun List<ExchangeRate>.timeRetrievedForCurrency(currency: Currency): Instant? {
    return firstOrNull { it.fromCurrency == currency.textCode || it.toCurrency == currency.textCode }
      ?.timeRetrieved
  }
}
