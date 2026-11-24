use serde::{Deserialize, Serialize};
use time::{Date, Duration, OffsetDateTime};
use tracing::event;

use crate::entities::MobilePayTransaction;
use crate::spend_rules::errors::SpendRuleCheckError;
use bdk_utils::bdk::bitcoin::Txid;
use types::account::identifiers::AccountId;
use types::serde::{deserialize_ts, serialize_ts};

use crate::util::MobilepayDatetimeError;

const RETENTION_DAYS: i64 = 30;

/// Uniquely defines a transaction in `DailySpendingRecord` so we can avoid updating a spending list with a transaction that is already accounted for
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct SpendingEntry {
    /// The transaction ID of the spend, used to deduplicate transactions in the database
    pub txid: Txid,
    /// The timestamp of the spend in UTC
    #[serde(serialize_with = "serialize_ts", deserialize_with = "deserialize_ts")]
    pub timestamp: OffsetDateTime,
    /// The total amount leaving the customer's wallet, including miner fees when
    /// `debit_includes_fees` is true.
    pub outflow_amount: u64,
    /// The total value of wallet-owned outputs. Zero for records persisted before this field existed.
    #[serde(default)]
    pub change_amount: u64,
    /// Distinguishes fee-inclusive entries from records written before wallet-debit accounting.
    /// Missing values deserialize to false so strict history enforcement can reject legacy entries.
    #[serde(default)]
    pub debit_includes_fees: bool,
}

/// A record of the total amount spent (or at least cosigned by f8e) by an account on a given day.
/// This is used to enforce daily spending limits.
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct DailySpendingRecord {
    /// The account ID of the customer who owns these spends.
    /// Used as the partition key in the database
    pub account_id: AccountId,
    /// Version of the record. Used for optimistic locking. Not for schema versioning.
    pub(crate) version: u64,
    /// The UTC date for this record of spends.
    /// Used as the range key in the database
    pub date: Date,
    /// The unix epoch time in seconds at which this record will be deleted from the database
    #[serde(serialize_with = "serialize_ts", deserialize_with = "deserialize_ts")]
    pub expiring_at: OffsetDateTime,
    /// The transactions that were spent on this day
    spending_entries: Vec<SpendingEntry>,
}

impl DailySpendingRecord {
    pub fn try_new(account_id: &AccountId, date: Date) -> Result<Self, MobilepayDatetimeError> {
        Ok(Self {
            account_id: account_id.clone(),
            version: 0,
            date,
            expiring_at: date
                .checked_add(Duration::days(RETENTION_DAYS))
                .ok_or_else(|| {
                    MobilepayDatetimeError::DateMathError(format!("{date} + {RETENTION_DAYS}"))
                })?
                .midnight() // make all dates be at midnight for consistency in comparing them
                .assume_utc(), // expiring_at is used by the database to determine when to delete the record. we can ignore timezones here.
            spending_entries: vec![],
        })
    }

    pub fn update_with_transaction(
        &mut self,
        transaction: &MobilePayTransaction<'_>,
    ) -> Result<(), SpendRuleCheckError> {
        let txid = transaction.psbt().unsigned_tx.compute_txid();
        if !self.spending_entries.iter().any(|entry| entry.txid == txid) {
            let debit = transaction.debit()?;
            self.spending_entries.push(SpendingEntry {
                txid,
                timestamp: OffsetDateTime::now_utc(),
                outflow_amount: debit.total_amount,
                change_amount: debit.change_amount,
                debit_includes_fees: true,
            });
            if self.spending_entries.len() > 2000 {
                // NB: DDB max item size is 400kb
                // With the current schema, each [SpendingEntry] is ~150 bytes. That means we can have up to
                // DailySpendRecord takes 138 bytes of data with no SpendingEntries. Each SpendingEntry takes
                // ~150 bytes. That means that we can have ~2600 SpendingEntries in a DailySpendingRecord
                // We expect power users will have 10's of transactions a day, but to be sure we'll emit
                // an event if we see anyone at more than 2000 (~77% utilization) which would mean maybe
                // we need to look at a new scheme or make product changes
                event!(
                    tracing::Level::WARN,
                    "{}",
                    format!("DailySpendRecord for account {} and date {} has more than 2000 SpendingEntries", self.account_id.to_string(), self.date)
                )
            }
        } else {
            // we shouldn't really ever have a txid collision because there's a PSBT cache in front
            // of the service, so emitting an event if it happens incase we need to debug a failing cache
            event!(
                tracing::Level::WARN,
                "{}",
                format!(
                    "Transaction ID {} already in DailySpendingRecord, not putting it in again",
                    txid
                )
            );
        }
        Ok(())
    }

    pub fn get_spending_entries(&self) -> &Vec<SpendingEntry> {
        &self.spending_entries
    }

    /// Remove a spending entry by transaction ID. Returns true if an entry was removed.
    pub fn remove_spending_entry(&mut self, txid: &Txid) -> bool {
        let original_len = self.spending_entries.len();
        self.spending_entries.retain(|entry| &entry.txid != txid);
        self.spending_entries.len() < original_len
    }

    /// return a copy of self with an updated internal version number (for optimistic locking)
    pub fn clone_and_bump_version(&self) -> DailySpendingRecord {
        DailySpendingRecord {
            version: self.version + 1,
            ..self.clone()
        }
    }
}

#[cfg(test)]
mod tests {
    use std::ops::Sub;
    use std::str::FromStr;

    use bdk_utils::bdk::bitcoin::transaction::Version;
    use time::{Date, Duration, OffsetDateTime};

    use crate::entities::MobilePayTransaction;
    use bdk_utils::bdk::bitcoin::absolute::{Height, LockTime};
    use bdk_utils::bdk::bitcoin::psbt::Psbt;
    use bdk_utils::bdk::bitcoin::{
        Address, Amount, OutPoint, ScriptBuf, Sequence, Transaction, TxIn, TxOut, Witness,
    };
    use bdk_utils::error::BdkUtilError;
    use bdk_utils::{AttributableWallet, SpkWithDerivationPaths};
    use types::account::identifiers::AccountId;

    use crate::daily_spend_record::entities::{DailySpendingRecord, SpendingEntry, RETENTION_DAYS};
    use crate::util::MobilepayDatetimeError;

    struct DummyWallet {
        is_mine_scripts: Vec<ScriptBuf>,
    }

    impl DummyWallet {
        fn new(is_mine_scripts: Vec<ScriptBuf>) -> Self {
            Self { is_mine_scripts }
        }
    }

    impl AttributableWallet for DummyWallet {
        fn is_addressed_to_self(&self, _psbt: &Psbt) -> Result<bool, BdkUtilError> {
            Ok(true)
        }

        fn all_inputs_are_from_self(&self, _psbt: &Psbt) -> Result<bool, BdkUtilError> {
            Ok(true)
        }

        fn is_my_psbt_address(&self, spk: &SpkWithDerivationPaths) -> Result<bool, BdkUtilError> {
            Ok(self.is_mine_scripts.contains(&spk.script_pubkey))
        }
    }

    #[test]
    fn update_spending_record() {
        let dummy_transaction = Transaction {
            version: Version::TWO,
            lock_time: LockTime::ZERO,
            input: Vec::new(),
            output: Vec::new(),
        };
        let psbt = Psbt::from_unsigned_tx(dummy_transaction).unwrap();
        let dummy_wallet = DummyWallet::new(vec![]);

        let account_id = AccountId::gen().unwrap();
        let mut spending_record =
            DailySpendingRecord::try_new(&account_id, OffsetDateTime::now_utc().date()).unwrap();

        spending_record
            .update_with_transaction(&MobilePayTransaction::new(&dummy_wallet, &psbt))
            .unwrap();

        assert_eq!(spending_record.spending_entries.len(), 1)
    }

    #[test]
    fn reject_record_with_date_past_retention() {
        let date_past_retention = Date::MAX.sub(Duration::days(RETENTION_DAYS - 1));
        let account_id = AccountId::gen().unwrap();
        let result = DailySpendingRecord::try_new(&account_id, date_past_retention);

        match result {
            Err(MobilepayDatetimeError::DateMathError(_)) => (),
            _ => panic!("DailySpendRecord should not be created."),
        }
    }

    #[test]
    fn do_not_update_spending_entries_with_duplicate_txid() {
        let transaction = create_test_transaction();
        let psbt = Psbt::from_unsigned_tx(transaction).unwrap();
        let dummy_wallet = DummyWallet::new(vec![]);

        let account_id = AccountId::gen().unwrap();
        let mut spending_record =
            DailySpendingRecord::try_new(&account_id, OffsetDateTime::now_utc().date()).unwrap();

        spending_record
            .update_with_transaction(&MobilePayTransaction::new(&dummy_wallet, &psbt))
            .unwrap();

        // We should not be pushing this to the spending_entries array again since there will be a
        // txid clash.
        spending_record
            .update_with_transaction(&MobilePayTransaction::new(&dummy_wallet, &psbt))
            .unwrap();

        assert_eq!(spending_record.spending_entries.len(), 1)
    }

    fn create_test_transaction() -> Transaction {
        Transaction {
            version: Version::TWO,
            lock_time: LockTime::ZERO,
            input: Vec::new(),
            output: Vec::new(),
        }
    }

    fn psbt_with_outputs(outputs: Vec<TxOut>, input_value: u64) -> Psbt {
        let transaction = Transaction {
            version: Version::TWO,
            lock_time: LockTime::ZERO,
            input: vec![TxIn {
                previous_output: OutPoint::default(),
                script_sig: ScriptBuf::new(),
                sequence: Sequence::MAX,
                witness: Witness::new(),
            }],
            output: outputs,
        };
        let mut psbt = Psbt::from_unsigned_tx(transaction).unwrap();
        psbt.inputs[0].witness_utxo = Some(TxOut {
            value: Amount::from_sat(input_value),
            script_pubkey: ScriptBuf::new(),
        });
        psbt
    }

    #[test]
    fn update_with_psbt_splits_outflow_and_change() {
        let recipient_script = Address::from_str("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
            .unwrap()
            .assume_checked()
            .script_pubkey();
        let change_script = Address::from_str("bc1qvh30c5k24q4z2h6e88tvsv7x3xyj7m4g37e498")
            .unwrap()
            .assume_checked()
            .script_pubkey();
        let psbt = psbt_with_outputs(
            vec![
                TxOut {
                    value: Amount::from_sat(700_000),
                    script_pubkey: recipient_script,
                },
                TxOut {
                    value: Amount::from_sat(160_000),
                    script_pubkey: change_script.clone(),
                },
            ],
            870_000,
        );
        let dummy_wallet = DummyWallet::new(vec![change_script]);

        let account_id = AccountId::gen().unwrap();
        let mut spending_record =
            DailySpendingRecord::try_new(&account_id, OffsetDateTime::now_utc().date()).unwrap();

        spending_record
            .update_with_transaction(&MobilePayTransaction::new(&dummy_wallet, &psbt))
            .unwrap();

        let entry = &spending_record.spending_entries[0];
        assert_eq!(entry.outflow_amount, 710_000);
        assert_eq!(entry.change_amount, 160_000);
        assert!(entry.debit_includes_fees);
    }

    #[test]
    fn change_amount_defaults_to_zero_for_records_persisted_before_it_existed() {
        let entry = SpendingEntry {
            txid: create_test_transaction().compute_txid(),
            timestamp: OffsetDateTime::now_utc(),
            outflow_amount: 42,
            change_amount: 7,
            debit_includes_fees: true,
        };

        let mut value = serde_json::to_value(&entry).unwrap();
        value.as_object_mut().unwrap().remove("change_amount");

        let deserialized: SpendingEntry = serde_json::from_value(value).unwrap();
        assert_eq!(deserialized.outflow_amount, 42);
        assert_eq!(deserialized.change_amount, 0);
    }

    #[test]
    fn fee_inclusive_marker_defaults_to_false_for_legacy_records() {
        let entry = SpendingEntry {
            txid: create_test_transaction().compute_txid(),
            timestamp: OffsetDateTime::now_utc(),
            outflow_amount: 42,
            change_amount: 7,
            debit_includes_fees: true,
        };

        let mut value = serde_json::to_value(&entry).unwrap();
        value.as_object_mut().unwrap().remove("debit_includes_fees");

        let deserialized: SpendingEntry = serde_json::from_value(value).unwrap();
        assert!(!deserialized.debit_includes_fees);
    }

    #[test]
    fn remove_spending_entry_returns_true_when_entry_exists() {
        let transaction = create_test_transaction();
        let txid = transaction.compute_txid();
        let psbt = Psbt::from_unsigned_tx(transaction).unwrap();
        let dummy_wallet = DummyWallet::new(vec![]);

        let account_id = AccountId::gen().unwrap();
        let mut spending_record =
            DailySpendingRecord::try_new(&account_id, OffsetDateTime::now_utc().date()).unwrap();

        spending_record
            .update_with_transaction(&MobilePayTransaction::new(&dummy_wallet, &psbt))
            .unwrap();
        assert_eq!(spending_record.spending_entries.len(), 1);

        let removed = spending_record.remove_spending_entry(&txid);

        assert!(removed);
        assert_eq!(spending_record.spending_entries.len(), 0);
    }

    #[test]
    fn remove_spending_entry_returns_false_when_entry_does_not_exist() {
        let transaction = create_test_transaction();
        let txid = transaction.compute_txid();

        let account_id = AccountId::gen().unwrap();
        let mut spending_record =
            DailySpendingRecord::try_new(&account_id, OffsetDateTime::now_utc().date()).unwrap();

        let removed = spending_record.remove_spending_entry(&txid);

        assert!(!removed);
    }

    #[test]
    fn remove_spending_entry_only_removes_matching_entry() {
        let tx1 = create_test_transaction();
        let mut tx2 = create_test_transaction();
        tx2.lock_time = LockTime::Blocks(Height::from_consensus(100).unwrap());
        let txid1 = tx1.compute_txid();
        let txid2 = tx2.compute_txid();
        let psbt1 = Psbt::from_unsigned_tx(tx1).unwrap();
        let psbt2 = Psbt::from_unsigned_tx(tx2).unwrap();
        let dummy_wallet = DummyWallet::new(vec![]);

        let account_id = AccountId::gen().unwrap();
        let mut spending_record =
            DailySpendingRecord::try_new(&account_id, OffsetDateTime::now_utc().date()).unwrap();

        spending_record
            .update_with_transaction(&MobilePayTransaction::new(&dummy_wallet, &psbt1))
            .unwrap();
        spending_record
            .update_with_transaction(&MobilePayTransaction::new(&dummy_wallet, &psbt2))
            .unwrap();
        assert_eq!(spending_record.spending_entries.len(), 2);

        let removed = spending_record.remove_spending_entry(&txid1);

        assert!(removed);
        assert_eq!(spending_record.spending_entries.len(), 1);
        assert_eq!(spending_record.spending_entries[0].txid, txid2);
    }
}
