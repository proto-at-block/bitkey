use instrumentation::metrics::{
    factory::Counter, factory::Histogram, factory::MetricsFactory, KeyValue,
};
use once_cell::sync::Lazy;
use std::future::Future;
use time::OffsetDateTime;

pub(crate) const FACTORY_NAME: &str = "mobile_pay";

pub(crate) static FACTORY: Lazy<MetricsFactory> = Lazy::new(|| MetricsFactory::new(FACTORY_NAME));

// Counters

// Counts the number of attempts to sign Mobile Pay above spending limit. This number should
// *always* be 0.
pub(crate) static MOBILE_PAY_COSIGN_OVERFLOW: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("cosign_overflow", None));

// Counts the number of attempts to co-sign a private Mobile Pay PSBT where the change total,
// plus change already recorded today, exceeds the daily change cap.
pub(crate) static MOBILE_PAY_CHANGE_CAP_OVERFLOW: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("change_cap_overflow", None));

// Counts the number of private Mobile Pay co-sign attempts evaluated against the daily change
// cap: the denominator for `change_cap_overflow`.
pub(crate) static MOBILE_PAY_CHANGE_CAP_CHECKED: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("change_cap_checked", None));

// Counts the number of attempts to sign a Mobile Pay PSBT where not all the inputs belong to
// the user's wallet. This number should *always* be 0.
pub(crate) static MOBILE_PAY_INPUTS_DO_NOT_BELONG_TO_SELF: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("inputs_do_not_belong_to_self", None));

// Counts the number of attempts to sign a Mobile Pay PSBT where not all the outputs belong to
// the user's wallet. This number should *always* be 0.
pub(crate) static MOBILE_PAY_OUTPUTS_BELONG_TO_SELF: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("outputs_belong_to_self", None));

// Counts the number of attempts to sign a Sweep PSBT where the outputs belong to an external wallet.
// This number should *always* be 0.
pub(crate) static SWEEP_OUTPUTS_DONT_BELONG_TO_ACTIVE_KEYSET: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("outputs_dont_belong_to_active_keyset", None));

// Counts one result per PSBT of a `sign-transactions` page, tagged with its status and, for a
// rejected PSBT, its code. Counted before the page-level destination check, so it includes
// results that a 409 page later drops.
pub(crate) static SIGN_TRANSACTIONS_RESULT: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("sign_transactions_result", None));

// Commitment rejections carry no amounts, indexes, account IDs, or per-output labels.
pub(crate) static CHANGE_COMMITMENT_REQUIRED: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("change_commitment_required", None));
pub(crate) static CHANGE_PROOF_INVALID: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("change_proof_invalid", None));
pub(crate) static CHANGE_INDEX_LIMIT_EXCEEDED: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("change_index_limit_exceeded", None));

// Histograms

// Measures the spread of how long it takes to cosign a transaction.
pub(crate) static TIME_TO_COSIGN: Lazy<Histogram<u64>> =
    Lazy::new(|| FACTORY.u64_histogram("time_to_cosign", Some("ms")));

// Measured the spread of how long it takes for F8e to broadcast a transaction.
pub(crate) static TIME_TO_BROADCAST: Lazy<Histogram<u64>> =
    Lazy::new(|| FACTORY.u64_histogram("f8e_time_to_broadcast", Some("ms")));

// Measures the spread of how long it takes for F8e to check spending rules for a transaction.
pub(crate) static TIME_TO_CHECK_SPENDING_RULES: Lazy<Histogram<u64>> =
    Lazy::new(|| FACTORY.u64_histogram("f8e_time_to_check_spending_rules", Some("ms")));

// Measures how many PSBTs each `sign-transactions` page holds, after the cap and empty checks.
pub(crate) static SIGN_TRANSACTIONS_PAGE_SIZE: Lazy<Histogram<u64>> =
    Lazy::new(|| FACTORY.u64_histogram("sign_transactions_page_size", None));

// Counts the number of successful server co-sign requests
pub(crate) static COSIGN_SUCCESS: Lazy<Counter<u64>> =
    Lazy::new(|| FACTORY.u64_counter("cosign_success", None));

const SIGNING_CONTEXT: &str = "signing_context";
pub const SIGNING_STRATEGY_KEY: &str = "signing_strategy";
pub const MOBILE_PAY_VALUE: &str = "mobile_pay";
pub const SWEEP_VALUE: &str = "sweep";
pub const KEYSET_TYPE_KEY: &str = "keyset_type";
pub const LEGACY_VALUE: &str = "legacy";
pub const PRIVATE_VALUE: &str = "private";
pub const APP_ID_KEY: &str = "app_id";
pub const STATUS_KEY: &str = "status";
pub const CODE_KEY: &str = "code";

pub(crate) async fn record_histogram_async<T, F, Fut>(
    metric: Histogram<u64>,
    context: &str,
    func: F,
) -> T
where
    F: FnOnce() -> Fut,
    Fut: Future<Output = T>,
{
    let start_time = OffsetDateTime::now_utc();
    let result = func().await;
    let duration = (OffsetDateTime::now_utc() - start_time).whole_milliseconds() as u64;
    let attributes = [KeyValue::new(SIGNING_CONTEXT, context.to_string())];
    metric.record(duration, &attributes);
    result
}

pub(crate) fn record_histogram<T, F>(metric: Histogram<u64>, context: &str, func: F) -> T
where
    F: FnOnce() -> T,
{
    let start_time = OffsetDateTime::now_utc();
    let result = func();
    let duration = (OffsetDateTime::now_utc() - start_time).whole_milliseconds() as u64;
    let attributes = [KeyValue::new(SIGNING_CONTEXT, context.to_string())];
    metric.record(duration, &attributes);
    result
}
