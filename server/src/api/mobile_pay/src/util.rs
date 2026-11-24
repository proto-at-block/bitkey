use crate::spend_rules::errors::SpendRuleCheckError;
use bdk_utils::bdk::bitcoin::Txid;
use bdk_utils::WalletDebit;
use errors::ApiError;
use thiserror::Error;
use time::{Duration, OffsetDateTime, Time, UtcOffset};
use types::account::spend_limit::SpendingLimit;

use crate::daily_spend_record::entities::SpendingEntry;

const START_OF_WINDOW_HOUR: u8 = 3; // 3 AM is the start of the quickspend window

#[derive(Error, Debug, Clone)]
pub enum MobilepayDatetimeError {
    #[error("Could not perform datetime arithmetic {0}")]
    DateMathError(String),
}

impl From<MobilepayDatetimeError> for ApiError {
    fn from(value: MobilepayDatetimeError) -> Self {
        match value {
            MobilepayDatetimeError::DateMathError(msg) => {
                ApiError::GenericInternalApplicationError(format!(
                    "Failed at internal datetime conversion: {msg}"
                ))
            }
        }
    }
}

pub(crate) fn total_sats_spent_today(
    spending_entries: &[&SpendingEntry],
    limit: &SpendingLimit,
    now_utc: OffsetDateTime,
    require_fee_inclusive_history: bool,
) -> Result<u64, String> {
    let start_of_window_utc = start_of_spending_window(limit, now_utc)?;
    if require_fee_inclusive_history
        && spending_entries
            .iter()
            .any(|spend| spend.timestamp >= start_of_window_utc && !spend.debit_includes_fees)
    {
        return Err(
            "Active spending history predates fee-inclusive wallet debit accounting".to_owned(),
        );
    }
    total_sats_in_window(spending_entries, start_of_window_utc, |spend| {
        spend.outflow_amount
    })
}

pub(crate) fn total_change_sats_today(
    spending_entries: &[&SpendingEntry],
    limit: &SpendingLimit,
    now_utc: OffsetDateTime,
) -> Result<u64, String> {
    let start_of_window_utc = start_of_spending_window(limit, now_utc)?;
    total_sats_in_window(spending_entries, start_of_window_utc, |spend| {
        spend.change_amount
    })
}

fn start_of_spending_window(
    limit: &SpendingLimit,
    now_utc: OffsetDateTime,
) -> Result<OffsetDateTime, String> {
    let timezone_offset = limit.time_zone_offset;
    let current_timezone_dt = now_utc.to_offset(timezone_offset);
    let start_of_window_time = Time::from_hms(START_OF_WINDOW_HOUR, 0, 0)
        .map_err(|_| "Invalid start of window time".to_owned())?;

    let start_of_window_dt = if current_timezone_dt.hour() < START_OF_WINDOW_HOUR {
        (current_timezone_dt - Duration::DAY).replace_time(start_of_window_time)
    } else {
        current_timezone_dt.replace_time(start_of_window_time)
    };

    Ok(start_of_window_dt.to_offset(UtcOffset::UTC))
}

fn total_sats_in_window(
    spending_entries: &[&SpendingEntry],
    start_of_window_utc: OffsetDateTime,
    amount: impl Fn(&SpendingEntry) -> u64,
) -> Result<u64, String> {
    spending_entries
        .iter()
        .filter(|&spend| spend.timestamp >= start_of_window_utc)
        .try_fold(0u64, |acc, &spend| {
            acc.checked_add(amount(spend))
                .ok_or_else(|| "Spending history amount overflowed".to_owned())
        })
}

/// A retry of an already-recorded transaction must not count the same txid once in
/// history and again as the transaction currently being evaluated.
pub(crate) fn spending_history_excluding<'a>(
    spending_history: &[&'a SpendingEntry],
    txid: Txid,
    debit: &WalletDebit,
    require_fee_inclusive_history: bool,
) -> Result<Vec<&'a SpendingEntry>, SpendRuleCheckError> {
    // Input values and change metadata are outside the txid. Only deduplicate a retry
    // whose charge matches every entry in both daily records, before signing it again.
    if spending_history.iter().any(|entry| {
        // Old writers can also strip the marker from a fee-inclusive entry when rewriting
        // a daily record. During transition, accept either encoding without dropping checks.
        let matches_amount = entry.outflow_amount == debit.total_amount
            || (!entry.debit_includes_fees
                && !require_fee_inclusive_history
                && entry.outflow_amount == debit.payment_amount);
        entry.txid == txid
            && ((!entry.debit_includes_fees && require_fee_inclusive_history)
                || !matches_amount
                || entry.change_amount != debit.change_amount)
    }) {
        return Err(SpendRuleCheckError::RecordedSpendMismatch);
    }
    Ok(spending_history
        .iter()
        .copied()
        .filter(|entry| entry.txid != txid)
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;
    use bdk_utils::bdk::bitcoin::hashes::Hash;
    use time::macros::datetime;

    fn entry(timestamp: OffsetDateTime, amount: u64, includes_fees: bool) -> SpendingEntry {
        SpendingEntry {
            txid: Txid::all_zeros(),
            timestamp,
            outflow_amount: amount,
            change_amount: 0,
            debit_includes_fees: includes_fees,
        }
    }

    #[rstest::rstest]
    #[case::legacy_payment(false, false, 1_000, 400, true)]
    #[case::stripped_marker(false, false, 1_100, 400, true)]
    #[case::strict_legacy_payment(false, true, 1_000, 400, false)]
    #[case::strict_stripped_marker(false, true, 1_100, 400, false)]
    #[case::marked_transition(true, false, 1_100, 400, true)]
    #[case::marked_strict(true, true, 1_100, 400, true)]
    #[case::marked_payment_is_not_debit(true, false, 1_000, 400, false)]
    #[case::wrong_payment(false, false, 900, 400, false)]
    #[case::wrong_change(false, false, 1_000, 399, false)]
    fn retry_checks_preserve_both_encodings_only_during_transition(
        #[case] marked: bool,
        #[case] strict: bool,
        #[case] recorded_amount: u64,
        #[case] recorded_change: u64,
        #[case] accepted: bool,
    ) {
        let debit = WalletDebit {
            payment_amount: 1_000,
            fee_amount: 100,
            total_amount: 1_100,
            change_amount: 400,
        };
        let retry = SpendingEntry {
            change_amount: recorded_change,
            ..entry(datetime!(2026-11-11 12:00 UTC), recorded_amount, marked)
        };
        let unrelated = SpendingEntry {
            txid: Txid::from_byte_array([1; 32]),
            ..entry(datetime!(2026-11-11 12:00 UTC), 500, true)
        };
        let result = spending_history_excluding(&[&retry, &unrelated], retry.txid, &debit, strict);
        if accepted {
            let remaining = result.unwrap();
            assert_eq!(remaining.len(), 1);
            assert_eq!(remaining[0].txid, unrelated.txid);
        } else {
            assert!(matches!(
                result,
                Err(SpendRuleCheckError::RecordedSpendMismatch)
            ));
        }
    }

    #[test]
    fn legacy_history_ages_out_at_customer_local_reset() {
        let limit = SpendingLimit {
            time_zone_offset: UtcOffset::from_hms(-5, 0, 0).unwrap(),
            ..Default::default()
        };
        let legacy = entry(datetime!(2026-11-09 08:00 UTC), 1_000, false);
        let current = entry(datetime!(2026-11-10 08:00 UTC), 200, true);
        let history = [&legacy, &current];

        assert_eq!(
            total_sats_spent_today(&history, &limit, datetime!(2026-11-10 07:59 UTC), false),
            Ok(1_200)
        );
        // At 02:59 local, yesterday's 03:00 transaction is still in the active window.
        assert!(
            total_sats_spent_today(&history, &limit, datetime!(2026-11-10 07:59 UTC), true)
                .is_err()
        );
        assert_eq!(
            total_sats_spent_today(&history, &limit, datetime!(2026-11-10 08:00 UTC), true),
            Ok(200)
        );
    }

    #[test]
    fn fee_inclusive_spending_history_rejects_overflow() {
        let now = datetime!(2026-11-10 12:00 UTC);
        let first = entry(now, u64::MAX, true);
        let second = entry(now, 1, true);
        assert!(
            total_sats_spent_today(&[&first, &second], &SpendingLimit::default(), now, true)
                .is_err()
        );
    }
}
