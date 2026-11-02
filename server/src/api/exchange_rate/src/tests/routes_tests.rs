use crate::routes::{Config as ExchangeRateRouteConfig, RouteState};
use crate::service::{cache_ttl, ChartCacheKey, Service as ExchangeRateService};
use account::service::tests::construct_test_account_service;
use axum::body::Body;
use axum::http::Request;
use feature_flags::config::Config;
use http_body_util::BodyExt;
use http_server::router::RouterBuilder;
use moka::future::{Cache, CacheBuilder};
use serde_json::Value;
use std::collections::HashMap;
use time::OffsetDateTime;
use tower::ServiceExt;
use types::currencies::CurrencyCode;
use types::currencies::CurrencyCode::USD;
use types::exchange_rate::local_rate_provider::LOCAL_ONE_BTC_IN_FIAT;
use types::exchange_rate::{ExchangeRateChartData, PriceAt};

async fn setup_environment() {
    std::env::set_var("COINGECKO_API_KEY", "fake-api-key");
}

async fn initialize_and_populate_cache(
    days: u16,
    currency: CurrencyCode,
    data: ExchangeRateChartData,
) -> Cache<ChartCacheKey, ExchangeRateChartData> {
    let cache = CacheBuilder::new(1).build();
    cache
        .insert(ChartCacheKey::new(currency, days, 1), data)
        .await;
    cache
}

async fn create_exchange_rate_service_with_caches() -> ExchangeRateService {
    let days = 1;
    let day_cache_data = ExchangeRateChartData {
        from_currency: USD,
        to_currency: USD,
        exchange_rates: vec![PriceAt {
            timestamp: OffsetDateTime::from_unix_timestamp(1721771022).unwrap(),
            price: 1.0,
        }],
    };
    let day_cache = initialize_and_populate_cache(days, USD, day_cache_data).await;
    let mut chart_caches: HashMap<u64, Cache<ChartCacheKey, ExchangeRateChartData>> =
        HashMap::new();
    chart_caches.insert(cache_ttl::FIVE_MINUTES, day_cache);

    ExchangeRateService::new_from_caches(CacheBuilder::new(1).build(), chart_caches)
}

#[tokio::test]
async fn test_get_chart_data() {
    // Arrange
    setup_environment().await;
    let feature_flags_service = Config::new_with_overrides(HashMap::new())
        .to_service()
        .await
        .unwrap();
    // cheating a bit here by short-circuiting via the cache
    // but we just need to know that the route is hooked up properly
    let exchange_rate_service = create_exchange_rate_service_with_caches().await;
    let account_service = construct_test_account_service().await;
    let route_state = RouteState(
        ExchangeRateRouteConfig {
            use_local_currency_exchange: false,
        },
        exchange_rate_service,
        feature_flags_service,
        account_service,
    );
    let app = route_state.basic_validation_router();
    let body = Body::from(r#"{"currency_code":"USD","days":1,"max_price_points":1}"#);
    let request = Request::builder()
        .uri("/api/exchange-rates/chart")
        .method("POST")
        .header("content-type", "application/json")
        .body(body)
        .unwrap();

    // Act
    let response = app.oneshot(request).await.unwrap();

    // Assert
    assert_eq!(response.status(), 200);
    let body = response.into_body().collect().await.unwrap().to_bytes();
    let body: Value = serde_json::from_slice(&body).unwrap();
    assert_eq!(
        body.to_string(),
        r#"{"exchange_rates":[{"price":1.0,"timestamp":"2024-07-23T21:43:42Z"}],"from_currency":"USD","to_currency":"USD"}"#
    );
}

async fn get_spot_rates(use_local_currency_exchange: bool) -> Value {
    let feature_flags_service = Config::new_with_overrides(HashMap::new())
        .to_service()
        .await
        .unwrap();
    let route_state = RouteState(
        ExchangeRateRouteConfig {
            use_local_currency_exchange,
        },
        ExchangeRateService::new(),
        feature_flags_service,
        construct_test_account_service().await,
    );
    let request = Request::builder()
        .uri("/api/exchange-rates")
        .method("GET")
        .body(Body::empty())
        .unwrap();

    let response = route_state.unauthed_router().oneshot(request).await.unwrap();

    assert_eq!(response.status(), 200);
    let body = response.into_body().collect().await.unwrap().to_bytes();
    serde_json::from_slice(&body).unwrap()
}

#[tokio::test]
async fn test_get_spot_rates_uses_local_provider_when_configured() {
    // No COINGECKO_API_KEY needed: the local provider must not construct a Coingecko client.
    let body = get_spot_rates(true).await;

    let rates = body["exchange_rates"].as_array().unwrap();
    let usd = rates
        .iter()
        .find(|rate| rate["to_currency"] == "USD")
        .expect("local provider serves a USD rate");
    assert_eq!(usd["from_currency"], "BTC");
    assert_eq!(usd["rate"].as_f64().unwrap(), LOCAL_ONE_BTC_IN_FIAT);
}
