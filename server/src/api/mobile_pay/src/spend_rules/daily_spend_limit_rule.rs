use super::Rule;
use crate::daily_spend_record::entities::SpendingEntry;
use crate::entities::{Features, MobilePayTransaction};
use crate::metrics;
use crate::spend_rules::errors::SpendRuleCheckError;
use crate::util::{spending_history_excluding, total_sats_spent_today};
use bdk_utils::bdk::bitcoin::psbt::Psbt;
use time::OffsetDateTime;

pub(crate) struct DailySpendingLimitRule<'a> {
    transaction: MobilePayTransaction<'a>,
    features: &'a Features,
    spending_history: &'a Vec<&'a SpendingEntry>,
    now_utc: OffsetDateTime,
}

impl<'a> DailySpendingLimitRule<'a> {
    pub fn new(
        transaction: MobilePayTransaction<'a>,
        features: &'a Features,
        spending_history: &'a Vec<&'a SpendingEntry>,
        now_utc: OffsetDateTime,
    ) -> Self {
        DailySpendingLimitRule {
            transaction,
            features,
            spending_history,
            now_utc,
        }
    }
}

impl Rule for DailySpendingLimitRule<'_> {
    /// Ensure that the total outflows for this PSBT plus the outflows so far today do not exceed
    /// the set spending limit
    fn check_transaction(&self, _psbt: &Psbt) -> Result<(), SpendRuleCheckError> {
        if !self.features.settings.limit.active {
            return Err(SpendRuleCheckError::SpendLimitInactive);
        }

        let debit = self.transaction.debit()?;
        let spending_history = spending_history_excluding(
            self.spending_history,
            self.transaction.psbt().unsigned_tx.compute_txid(),
            debit,
            self.features.require_fee_inclusive_history,
        )?;
        let total_spent = total_sats_spent_today(
            &spending_history,
            &self.features.settings.limit,
            self.now_utc,
            self.features.require_fee_inclusive_history,
        )
        .map_err(|err| SpendRuleCheckError::CouldNotFetchSpendAmount(err.to_string()))?;

        let total_spend_for_unsigned_transaction_sats = debit.total_amount;
        if total_spend_for_unsigned_transaction_sats
            .checked_add(total_spent)
            .is_some_and(|total_spend| self.features.daily_limit_sats >= total_spend)
        {
            Ok(())
        } else {
            metrics::MOBILE_PAY_COSIGN_OVERFLOW.add(1, &[]);
            Err(SpendRuleCheckError::SpendLimitExceeded(
                total_spend_for_unsigned_transaction_sats,
                total_spent,
                self.features.daily_limit_sats,
            ))
        }
    }
}

#[cfg(test)]
mod tests {
    use bdk_utils::bdk::bitcoin::consensus::deserialize;
    use bdk_utils::bdk::bitcoin::psbt::Psbt;
    use bdk_utils::bdk::bitcoin::{Amount, FeeRate, ScriptBuf, Txid};
    use bdk_utils::bdk::{AddressInfo, KeychainKind, Wallet};
    use bdk_utils::get_wallet_debit_for_psbt;
    use exchange_rate::currency_conversion::sats_for;
    use exchange_rate::service::Service as ExchangeRateService;
    use time::macros::datetime;
    use time::{Duration, OffsetDateTime, UtcOffset};
    use types::account::money::Money;
    use types::account::spend_limit::SpendingLimit;
    use types::currencies::CurrencyCode::USD;
    use types::exchange_rate::local_rate_provider::LocalRateProvider;

    use crate::daily_spend_record::entities::SpendingEntry;
    use crate::entities::{Features, MobilePayTransaction, Settings};
    use crate::spend_rules::daily_spend_limit_rule::DailySpendingLimitRule;
    use crate::spend_rules::errors::SpendRuleCheckError;
    use crate::spend_rules::test::{
        get_funded_wallet, omit_wallet_owned_outputs, private_transaction,
        private_wallet_psbt_without_change,
    };
    use crate::spend_rules::Rule;

    struct TransactionDetails {
        txid: Txid,
        confirmation_time: u64,
        sent: u64,
        received: u64,
    }

    fn generate_test_wallets_and_address() -> (Wallet, AddressInfo) {
        let source_wallet = get_funded_wallet(0);
        let mut destination_wallet = get_funded_wallet(1);
        let destination_address = destination_wallet.next_unused_address(KeychainKind::External);
        (source_wallet, destination_address)
    }

    async fn generate_psbt(source_wallet: &mut Wallet, recipient: ScriptBuf, m: &Money) -> Psbt {
        let spend_sat = sats_for(&ExchangeRateService::new(), LocalRateProvider::new(), m)
            .await
            .unwrap();
        let mut builder = source_wallet.build_tx();
        builder
            .add_recipient(recipient, Amount::from_sat(spend_sat))
            .fee_rate(FeeRate::from_sat_per_vb_unchecked(5));
        builder.finish().unwrap()
    }

    async fn generate_fake_transaction_details(
        sent_money: &Money,
        timestamp: OffsetDateTime,
    ) -> TransactionDetails {
        let sent = sats_for(
            &ExchangeRateService::new(),
            LocalRateProvider::new(),
            sent_money,
        )
        .await
        .unwrap();
        let fake_id = [0_u8; 32];
        TransactionDetails {
            txid: deserialize(&fake_id).unwrap(),
            received: 0,
            sent,
            confirmation_time: timestamp.unix_timestamp() as u64,
        }
    }

    /// Given a vector of transactions, generate a vector of Spending Entries
    fn generate_daily_spend_entries_for_tx_history(
        transactions: Vec<TransactionDetails>,
    ) -> Vec<SpendingEntry> {
        transactions
            .iter()
            .map(|tx| SpendingEntry {
                txid: tx.txid,
                timestamp: OffsetDateTime::from_unix_timestamp(tx.confirmation_time as i64)
                    .unwrap(),
                outflow_amount: tx.sent,
                change_amount: 0,
                debit_includes_fees: true,
            })
            .collect()
    }

    #[tokio::test]
    async fn tx_history_helper_function_works() {
        let spend_history = generate_daily_spend_entries_for_tx_history(vec![
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00,
                    currency_code: USD,
                },
                datetime!(2022-12-30 00:00:00 -5),
            )
            .await,
            generate_fake_transaction_details(
                &Money {
                    amount: 3_00,
                    currency_code: USD,
                },
                datetime!(2022-12-31 00:00:00 -5),
            )
            .await,
        ]);

        let expected_sats = sats_for(
            &ExchangeRateService::new(),
            LocalRateProvider::new(),
            &Money {
                amount: 3_00,
                currency_code: USD,
            },
        )
        .await
        .unwrap();

        assert_eq!(spend_history.len(), 2);
        let latest_date = spend_history
            .iter()
            .max_by_key(|entry| entry.timestamp)
            .unwrap();
        assert_eq!(latest_date.outflow_amount, expected_sats);
    }

    #[tokio::test]
    async fn daily_spend_limit_rule_allows_conformant_tx() {
        let (mut alice_wallet, bob_address) = generate_test_wallets_and_address();
        let psbt = generate_psbt(
            &mut alice_wallet,
            bob_address.address.script_pubkey(),
            &Money {
                amount: 2_00,
                currency_code: USD,
            },
        )
        .await;
        let settings = Settings {
            limit: SpendingLimit {
                active: true,
                amount: Money {
                    amount: 50_00, // More than what's spent
                    currency_code: USD,
                },
                ..Default::default()
            },
        };

        let daily_limit_sats = sats_for(
            &ExchangeRateService::new(),
            LocalRateProvider::new(),
            &settings.limit.amount,
        )
        .await
        .unwrap();

        let features = Features {
            settings,
            daily_limit_sats,
            change_cap_sats: None,
            require_fee_inclusive_history: false,
        };

        let spending_entries = Vec::new();
        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&alice_wallet, &psbt),
            &features,
            &spending_entries,
            OffsetDateTime::now_utc(),
        );
        assert!(rule.check_transaction(&psbt).is_ok());
    }

    #[rstest::rstest]
    #[case::unchanged(false)]
    #[case::changed(true)]
    #[tokio::test]
    async fn daily_spend_limit_rule_counts_replayed_transaction_once(#[case] changed: bool) {
        let (mut alice_wallet, bob_address) = generate_test_wallets_and_address();
        let psbt = generate_psbt(
            &mut alice_wallet,
            bob_address.address.script_pubkey(),
            &Money {
                amount: 2_00,
                currency_code: USD,
            },
        )
        .await;
        let debit = get_wallet_debit_for_psbt(&alice_wallet, &psbt).unwrap();
        let outflow_amount = debit.total_amount;
        let now = OffsetDateTime::now_utc();
        let features = Features {
            settings: Settings {
                limit: SpendingLimit {
                    active: true,
                    amount: Money {
                        amount: 2_00,
                        currency_code: USD,
                    },
                    ..Default::default()
                },
            },
            daily_limit_sats: outflow_amount,
            change_cap_sats: None,
            require_fee_inclusive_history: false,
        };
        let transaction_history = [SpendingEntry {
            txid: psbt.unsigned_tx.compute_txid(),
            timestamp: now,
            outflow_amount: outflow_amount - u64::from(changed),
            change_amount: debit.change_amount,
            debit_includes_fees: true,
        }];
        let spending_entries = transaction_history.iter().collect();

        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&alice_wallet, &psbt),
            &features,
            &spending_entries,
            now,
        );

        assert_eq!(
            rule.check_transaction(&psbt),
            if changed {
                Err(SpendRuleCheckError::RecordedSpendMismatch)
            } else {
                Ok(())
            },
        );
    }

    #[rstest::rstest]
    #[case::today_unchanged(false, false)]
    #[case::today_changed(false, true)]
    #[case::yesterday_unchanged(true, false)]
    #[case::yesterday_changed(true, true)]
    #[test]
    fn retry_must_preserve_recorded_debit(
        #[case] yesterday: bool,
        #[case] changed: bool,
        #[values(false, true)] stripped_marker: bool,
    ) {
        use crate::{daily_spend_record::entities::DailySpendingRecord, MobilePaySpendingRecord};
        use bdk_utils::ChaincodeDelegationCollaboratorWallet;
        use types::account::identifiers::AccountId;

        let (keyset, mut psbt) = private_wallet_psbt_without_change(2_000, 1_000);
        let wallet: ChaincodeDelegationCollaboratorWallet = keyset.clone().into();
        let now = OffsetDateTime::now_utc();
        let account = AccountId::gen().unwrap();
        let mut records = MobilePaySpendingRecord {
            today: DailySpendingRecord::try_new(&account, now.date()).unwrap(),
            yesterday: DailySpendingRecord::try_new(&account, (now - time::Duration::DAY).date())
                .unwrap(),
        };
        let record = if yesterday {
            &mut records.yesterday
        } else {
            &mut records.today
        };
        record
            .update_with_transaction(&MobilePayTransaction::new(&wallet, &psbt))
            .unwrap();
        if stripped_marker {
            let mut value = serde_json::to_value(&*record).unwrap();
            value["spending_entries"][0]
                .as_object_mut()
                .unwrap()
                .remove("debit_includes_fees");
            *record = serde_json::from_value(value).unwrap();
        }
        let txid = psbt.unsigned_tx.compute_txid();
        if changed {
            psbt.inputs[0].witness_utxo.as_mut().unwrap().value = Amount::from_sat(90_000);
        }
        assert_eq!(txid, psbt.unsigned_tx.compute_txid());
        let features = Features {
            settings: Settings {
                limit: SpendingLimit {
                    active: true,
                    ..Default::default()
                },
            },
            daily_limit_sats: 100_000,
            change_cap_sats: Some(100_000),
            require_fee_inclusive_history: false,
        };
        let entries = records.spending_entries();
        let result = DailySpendingLimitRule::new(
            private_transaction(&keyset, &psbt),
            &features,
            &entries,
            now,
        )
        .check_transaction(&psbt);
        let change_result = crate::spend_rules::daily_change_limit_rule::DailyChangeLimitRule::new(
            private_transaction(&keyset, &psbt),
            &features,
            &entries,
            now,
        )
        .check_transaction(&psbt);
        let expected = if changed {
            Err(SpendRuleCheckError::RecordedSpendMismatch)
        } else {
            Ok(())
        };
        assert_eq!(result, expected);
        assert_eq!(change_result, expected);
    }

    #[test]
    fn daily_spend_limit_rule_counts_omitted_change_as_spend() {
        let (mut wallet, recipient) = generate_test_wallets_and_address();
        let payment_amount = 1_000;
        let mut builder = wallet.build_tx();
        builder.add_recipient(
            recipient.address.script_pubkey(),
            Amount::from_sat(payment_amount),
        );
        let mut psbt = builder.finish().unwrap();
        omit_wallet_owned_outputs(&wallet, &mut psbt);
        let features = Features {
            settings: Settings {
                limit: SpendingLimit {
                    active: true,
                    ..Default::default()
                },
            },
            daily_limit_sats: payment_amount,
            change_cap_sats: None,
            require_fee_inclusive_history: false,
        };
        let spending_entries = Vec::new();
        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&wallet, &psbt),
            &features,
            &spending_entries,
            OffsetDateTime::now_utc(),
        );

        assert!(matches!(
            rule.check_transaction(&psbt),
            Err(SpendRuleCheckError::SpendLimitExceeded(debit, 0, limit))
                if debit > payment_amount && limit == payment_amount
        ));
    }

    #[test]
    fn private_daily_spend_limit_rule_counts_omitted_change_as_spend() {
        let payment_amount = 1_000;
        let (keyset, psbt) = private_wallet_psbt_without_change(50_000, payment_amount);
        let features = Features {
            settings: Settings {
                limit: SpendingLimit {
                    active: true,
                    ..Default::default()
                },
            },
            daily_limit_sats: payment_amount,
            change_cap_sats: None,
            require_fee_inclusive_history: false,
        };
        let spending_entries = Vec::new();
        let rule = DailySpendingLimitRule::new(
            private_transaction(&keyset, &psbt),
            &features,
            &spending_entries,
            OffsetDateTime::now_utc(),
        );

        assert_eq!(
            rule.check_transaction(&psbt),
            Err(SpendRuleCheckError::SpendLimitExceeded(
                50_000,
                0,
                payment_amount,
            ))
        );
    }

    #[tokio::test]
    async fn fee_exclusive_history_is_counted_during_transition_and_rejected_when_enforced() {
        let (mut wallet, recipient) = generate_test_wallets_and_address();
        let psbt = generate_psbt(
            &mut wallet,
            recipient.address.script_pubkey(),
            &Money {
                amount: 2_00,
                currency_code: USD,
            },
        )
        .await;
        let now = OffsetDateTime::now_utc();
        let mut features = Features {
            settings: Settings {
                limit: SpendingLimit {
                    active: true,
                    ..Default::default()
                },
            },
            daily_limit_sats: u64::MAX,
            change_cap_sats: None,
            require_fee_inclusive_history: false,
        };
        let history = [SpendingEntry {
            txid: deserialize(&[1_u8; 32]).unwrap(),
            timestamp: now,
            outflow_amount: 1,
            change_amount: 0,
            debit_includes_fees: false,
        }];
        let spending_entries = history.iter().collect();
        let debit = get_wallet_debit_for_psbt(&wallet, &psbt)
            .unwrap()
            .total_amount;
        features.daily_limit_sats = debit + 1;
        assert!(DailySpendingLimitRule::new(
            MobilePayTransaction::new(&wallet, &psbt),
            &features,
            &spending_entries,
            now
        )
        .check_transaction(&psbt)
        .is_ok());
        features.daily_limit_sats = debit;
        assert_eq!(
            DailySpendingLimitRule::new(
                MobilePayTransaction::new(&wallet, &psbt),
                &features,
                &spending_entries,
                now
            )
            .check_transaction(&psbt),
            Err(SpendRuleCheckError::SpendLimitExceeded(debit, 1, debit))
        );
        features.require_fee_inclusive_history = true;
        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&wallet, &psbt),
            &features,
            &spending_entries,
            now,
        );

        assert!(matches!(
            rule.check_transaction(&psbt),
            Err(SpendRuleCheckError::CouldNotFetchSpendAmount(message))
                if message.contains("predates fee-inclusive")
        ));
    }

    #[test]
    fn private_fee_exclusive_history_is_counted_during_transition_and_rejected_when_enforced() {
        let (keyset, psbt) = private_wallet_psbt_without_change(50_000, 1_000);
        let now = OffsetDateTime::now_utc();
        let mut features = Features {
            settings: Settings {
                limit: SpendingLimit {
                    active: true,
                    ..Default::default()
                },
            },
            daily_limit_sats: 50_001,
            ..Default::default()
        };
        let history = [SpendingEntry {
            txid: deserialize(&[1_u8; 32]).unwrap(),
            timestamp: now,
            outflow_amount: 1,
            change_amount: 0,
            debit_includes_fees: false,
        }];
        let entries = history.iter().collect();
        assert!(DailySpendingLimitRule::new(
            private_transaction(&keyset, &psbt),
            &features,
            &entries,
            now
        )
        .check_transaction(&psbt)
        .is_ok());
        features.daily_limit_sats = 50_000;
        assert_eq!(
            DailySpendingLimitRule::new(
                private_transaction(&keyset, &psbt),
                &features,
                &entries,
                now
            )
            .check_transaction(&psbt),
            Err(SpendRuleCheckError::SpendLimitExceeded(50_000, 1, 50_000))
        );
        features.require_fee_inclusive_history = true;
        assert!(matches!(
            DailySpendingLimitRule::new(
                private_transaction(&keyset, &psbt),
                &features,
                &entries,
                now
            )
            .check_transaction(&psbt),
            Err(SpendRuleCheckError::CouldNotFetchSpendAmount(_))
        ));
    }

    #[tokio::test]
    async fn daily_spend_limit_rule_doesnt_allow_nonconforming_tx() {
        let (mut alice_wallet, bob_address) = generate_test_wallets_and_address();
        let psbt = generate_psbt(
            &mut alice_wallet,
            bob_address.address.script_pubkey(),
            &Money {
                amount: 2_00,
                currency_code: USD,
            },
        )
        .await;
        let settings = Settings {
            limit: SpendingLimit {
                amount: Money {
                    amount: 1_00, // Less than what's spent
                    currency_code: USD,
                },
                ..Default::default()
            },
        };

        let daily_limit_sats = sats_for(
            &ExchangeRateService::new(),
            LocalRateProvider::new(),
            &settings.limit.amount,
        )
        .await
        .unwrap();

        let features = Features {
            settings,
            daily_limit_sats,
            change_cap_sats: None,
            require_fee_inclusive_history: false,
        };

        let spending_entries = Vec::new();
        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&alice_wallet, &psbt),
            &features,
            &spending_entries,
            OffsetDateTime::now_utc(),
        );
        assert!(rule.check_transaction(&psbt).is_err());
    }

    #[tokio::test]
    async fn daily_spend_limit_rule_doesnt_allow_with_current_daily_spend() {
        let (mut alice_wallet, bob_address) = generate_test_wallets_and_address();
        let midnight_utc = datetime!(2023-03-01 00:00:00 UTC); // Midnight EST
        let psbt = generate_psbt(
            &mut alice_wallet,
            bob_address.address.script_pubkey(),
            &Money {
                amount: 2_00,
                currency_code: USD,
            },
        )
        .await;
        let settings = Settings {
            limit: SpendingLimit {
                amount: Money {
                    amount: 5_00, // More than what's spent
                    currency_code: USD,
                },
                ..Default::default()
            },
        };

        let daily_limit_sats = sats_for(
            &ExchangeRateService::new(),
            LocalRateProvider::new(),
            &settings.limit.amount,
        )
        .await
        .unwrap();

        let transaction_history = generate_daily_spend_entries_for_tx_history(vec![
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00, // (4 + 2) > 5
                    currency_code: USD,
                },
                midnight_utc,
            )
            .await,
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00, // (4 + 2) > 5
                    currency_code: USD,
                },
                midnight_utc - Duration::hours(12),
            )
            .await,
        ]);

        let features = Features {
            settings,
            daily_limit_sats,
            change_cap_sats: None,
            require_fee_inclusive_history: false,
        };

        let spending_entries = transaction_history.iter().collect();

        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&alice_wallet, &psbt),
            &features,
            &spending_entries,
            midnight_utc,
        );
        assert!(rule.check_transaction(&psbt).is_err());
    }

    #[tokio::test]
    async fn daily_spend_limit_rule_for_timezone() {
        let (mut alice_wallet, bob_address) = generate_test_wallets_and_address();
        let midnight_est_in_utc = datetime!(2023-01-01 05:00:00 UTC); // Midnight EST
        let psbt = generate_psbt(
            &mut alice_wallet,
            bob_address.address.script_pubkey(),
            &Money {
                amount: 2_00,
                currency_code: USD,
            },
        )
        .await;
        let settings = Settings {
            limit: SpendingLimit {
                active: true,
                amount: Money {
                    amount: 5_00,
                    currency_code: USD,
                },
                time_zone_offset: UtcOffset::from_hms(-5, 0, 0).unwrap(),
            },
        };

        let daily_limit_sats = sats_for(
            &ExchangeRateService::new(),
            LocalRateProvider::new(),
            &settings.limit.amount,
        )
        .await
        .unwrap();

        // These transactions don't count towards the limit since it's more than 25 hours old
        let transaction_history = generate_daily_spend_entries_for_tx_history(vec![
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00,
                    currency_code: USD,
                },
                datetime!(2022-12-31 01:00:00 -5),
            )
            .await,
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00,
                    currency_code: USD,
                },
                datetime!(2022-12-31 02:00:00 -5),
            )
            .await,
        ]);
        let features = Features {
            settings,
            daily_limit_sats,
            change_cap_sats: None,
            require_fee_inclusive_history: false,
        };

        let spending_entries = transaction_history.iter().collect();
        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&alice_wallet, &psbt),
            &features,
            &spending_entries,
            midnight_est_in_utc,
        );
        assert!(rule.check_transaction(&psbt).is_ok());

        // These transactions fall into the window starting at 3 am so they'll count towards the limit
        let transaction_history = generate_daily_spend_entries_for_tx_history(vec![
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00,
                    currency_code: USD,
                },
                datetime!(2022-12-31 03:01:00 -5),
            )
            .await,
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00,
                    currency_code: USD,
                },
                datetime!(2022-12-31 03:01:00 -5),
            )
            .await,
        ]);

        let spending_entries = transaction_history.iter().collect();
        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&alice_wallet, &psbt),
            &features,
            &spending_entries,
            midnight_est_in_utc,
        );
        assert!(rule.check_transaction(&psbt).is_err());

        // These transactions fall into the window starting at 3 am so they'll count towards the limit
        let transaction_history = generate_daily_spend_entries_for_tx_history(vec![
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00,
                    currency_code: USD,
                },
                datetime!(2022-12-31 02:59:00 -5),
            )
            .await,
            generate_fake_transaction_details(
                &Money {
                    amount: 2_00,
                    currency_code: USD,
                },
                datetime!(2022-12-31 03:01:00 -5),
            )
            .await,
        ]);

        let spending_entries = transaction_history.iter().collect();
        let rule = DailySpendingLimitRule::new(
            MobilePayTransaction::new(&alice_wallet, &psbt),
            &features,
            &spending_entries,
            midnight_est_in_utc,
        );
        assert!(rule.check_transaction(&psbt).is_ok());
    }
}
