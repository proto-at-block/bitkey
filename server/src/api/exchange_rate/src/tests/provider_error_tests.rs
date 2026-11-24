use std::net::TcpListener;

use errors::ApiError;
use types::currencies::CurrencyCode::USD;
use types::exchange_rate::coingecko::RateProvider as CoingeckoRateProvider;

use crate::chart::ExchangeRateChartProvider;
use crate::currency_conversion::SpotExchangeRateProvider;
use crate::error::ExchangeRateError;

const API_KEY: &str = "super-secret-coingecko-key";

/// A Coingecko provider pointed at a local port with nothing listening, so every request fails at
/// the transport layer.
fn unreachable_coingecko_provider() -> CoingeckoRateProvider {
    let port = TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port();
    CoingeckoRateProvider {
        root_url: format!("http://127.0.0.1:{port}"),
        api_key: API_KEY.to_string(),
    }
}

fn assert_key_not_in_formatted(error: ExchangeRateError) {
    assert!(matches!(error, ExchangeRateError::ProviderUnreachable(_)));
    let display = error.to_string();
    let debug = format!("{error:?}");
    let api_error = format!("{:?}", ApiError::from(error));
    for formatted in [display, debug, api_error] {
        assert!(
            !formatted.contains(API_KEY),
            "API key leaked into formatted error: {formatted}"
        );
    }
}

#[tokio::test]
async fn test_raw_reqwest_error_contains_api_key() {
    // Guards the premise of the tests below: without stripping, the key does leak.
    let provider = unreachable_coingecko_provider();
    let error = provider.rate_request(&USD).send().await.unwrap_err();
    assert!(error.to_string().contains(API_KEY));
}

#[tokio::test]
async fn test_chart_provider_error_does_not_contain_api_key() {
    let provider = unreachable_coingecko_provider();
    let error = provider.chart_data(&USD, 1, 5).await.unwrap_err();
    assert_key_not_in_formatted(error);
}

#[tokio::test]
async fn test_spot_provider_error_does_not_contain_api_key() {
    let provider = unreachable_coingecko_provider();
    let Err(error) = SpotExchangeRateProvider::request(&provider, &USD).await else {
        panic!("expected the request to fail");
    };
    assert_key_not_in_formatted(error);
}
