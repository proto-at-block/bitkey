use feature_flags::flag::ContextKey;
use std::sync::Arc;
use strum_macros::Display;
use time::OffsetDateTime;
use tracing::instrument;
use types::account::entities::Account;
use types::account::spending::PrivateMultiSigSpendingKeyset;

use bdk_utils::bdk::bitcoin::psbt::Psbt;
use bdk_utils::bdk::Wallet;

use feature_flags::service::Service as FeatureFlagsService;
use screener::service::Service as ScreenerService;

use self::address_screening_rule::AddressScreeningRule;
use self::all_psbt_inputs_belong_to_wallet_rule::AllPsbtInputsBelongToWalletRule;
use self::all_psbt_outputs_belong_to_wallet_rule::AllPsbtOutputsBelongToWalletRule;
use self::daily_spend_limit_rule::DailySpendingLimitRule;
use self::no_psbt_outputs_belong_to_wallet_rule::NoPsbtOutputsBelongToWalletRule;
use crate::daily_spend_record::entities::SpendingEntry;
use crate::entities::{Features, MobilePayTransaction, TransactionVerificationFeatures};
use crate::spend_rules::all_psbt_inputs_belong_to_wallet_rule::AllPsbtInputsBelongToWalletRuleV2;
use crate::spend_rules::all_psbt_outputs_belong_to_wallet_rule::AllPsbtOutputsBelongToWalletRuleV2;
use crate::spend_rules::daily_change_limit_rule::DailyChangeLimitRule;
use crate::spend_rules::errors::SpendRuleCheckError;
use crate::spend_rules::no_psbt_outputs_belong_to_wallet_rule::NoPsbtOutputsBelongToWalletRuleV2;
use crate::spend_rules::transaction_verification_rule::TransactionVerificationRule;

mod address_screening_rule;
mod all_psbt_inputs_belong_to_wallet_rule;
pub(crate) mod change_commitment_rule;
mod daily_change_limit_rule;
mod daily_spend_limit_rule;
mod transaction_verification_rule;

mod no_psbt_outputs_belong_to_wallet_rule;

mod all_psbt_outputs_belong_to_wallet_rule;
pub mod errors;

pub trait Rule {
    fn check_transaction(&self, psbt: &Psbt) -> Result<(), SpendRuleCheckError>;
}

#[derive(Display)]
pub enum SpendRuleSet<'a> {
    MobilePay {
        transaction: MobilePayTransaction<'a>,
        rules: Vec<Box<dyn Rule + 'a>>,
    },
    Sweep {
        rules: Vec<Box<dyn Rule + 'a>>,
    },
    #[cfg(test)]
    Test {
        rules: Vec<Box<dyn Rule + 'a>>,
    },
}

impl<'a> SpendRuleSet<'a> {
    pub fn mobile_pay(
        account: &'a Account,
        transaction: MobilePayTransaction<'a>,
        source_wallet: &'a Wallet,
        features: &'a Features,
        spending_history: &'a Vec<&'a SpendingEntry>,
        screener_service: Arc<ScreenerService>,
        transaction_verification_features: Option<TransactionVerificationFeatures>,
        feature_flags_service: FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> Self {
        SpendRuleSet::MobilePay {
            rules: vec![
                Box::new(AddressScreeningRule::new(
                    screener_service,
                    feature_flags_service,
                    account,
                    source_wallet.network(),
                    context_key,
                )),
                Box::new(DailySpendingLimitRule::new(
                    transaction.clone(),
                    features,
                    spending_history,
                    OffsetDateTime::now_utc(),
                )),
                Box::new(NoPsbtOutputsBelongToWalletRule::new(source_wallet)),
                Box::new(TransactionVerificationRule::new(
                    transaction.clone(),
                    transaction_verification_features,
                )),
            ],
            transaction,
        }
    }

    pub fn mobile_pay_v2(
        account: &'a Account,
        transaction: MobilePayTransaction<'a>,
        private_keyset: &'a PrivateMultiSigSpendingKeyset,
        features: &'a Features,
        spending_history: &'a Vec<&'a SpendingEntry>,
        screener_service: Arc<ScreenerService>,
        transaction_verification_features: Option<TransactionVerificationFeatures>,
        feature_flags_service: FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> Self {
        SpendRuleSet::MobilePay {
            rules: vec![
                Box::new(AddressScreeningRule::new(
                    screener_service,
                    feature_flags_service,
                    account,
                    private_keyset.network.into(),
                    context_key,
                )),
                Box::new(DailySpendingLimitRule::new(
                    transaction.clone(),
                    features,
                    spending_history,
                    OffsetDateTime::now_utc(),
                )),
                Box::new(DailyChangeLimitRule::new(
                    transaction.clone(),
                    features,
                    spending_history,
                    OffsetDateTime::now_utc(),
                )),
                Box::new(NoPsbtOutputsBelongToWalletRuleV2::new(private_keyset)),
                Box::new(TransactionVerificationRule::new(
                    transaction.clone(),
                    transaction_verification_features,
                )),
            ],
            transaction,
        }
    }

    pub fn legacy_sweep(
        account: &'a Account,
        source_wallet: &'a Wallet,
        destination_wallet: &'a Wallet,
        screener_service: Arc<ScreenerService>,
        feature_flags_service: FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> Self {
        SpendRuleSet::Sweep {
            rules: vec![
                Box::new(AddressScreeningRule::new(
                    screener_service,
                    feature_flags_service,
                    account,
                    source_wallet.network(),
                    context_key,
                )),
                Box::new(AllPsbtInputsBelongToWalletRule::new(source_wallet)),
                Box::new(AllPsbtOutputsBelongToWalletRule::new(destination_wallet)),
            ],
        }
    }

    pub fn private_sweep(
        account: &'a Account,
        source_keyset: &'a PrivateMultiSigSpendingKeyset,
        destination_keyset: &'a PrivateMultiSigSpendingKeyset,
        screener_service: Arc<ScreenerService>,
        feature_flags_service: FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> Self {
        SpendRuleSet::Sweep {
            rules: vec![
                Box::new(AddressScreeningRule::new(
                    screener_service,
                    feature_flags_service,
                    account,
                    source_keyset.network.into(),
                    context_key,
                )),
                Box::new(AllPsbtInputsBelongToWalletRuleV2::new(source_keyset)),
                Box::new(AllPsbtOutputsBelongToWalletRuleV2::new(destination_keyset)),
            ],
        }
    }

    pub fn migration_sweep(
        account: &'a Account,
        source_wallet: &'a Wallet,
        destination_keyset: &'a PrivateMultiSigSpendingKeyset,
        screener_service: Arc<ScreenerService>,
        feature_flags_service: FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> Self {
        SpendRuleSet::Sweep {
            rules: vec![
                Box::new(AddressScreeningRule::new(
                    screener_service,
                    feature_flags_service,
                    account,
                    source_wallet.network(),
                    context_key,
                )),
                Box::new(AllPsbtInputsBelongToWalletRule::new(source_wallet)),
                Box::new(AllPsbtOutputsBelongToWalletRuleV2::new(destination_keyset)),
            ],
        }
    }

    // ONLY FOR INHERITANCE
    pub fn inheritance_downgrade_sweep(
        account: &'a Account,
        source_keyset: &'a PrivateMultiSigSpendingKeyset,
        destination_wallet: &'a Wallet,
        screener_service: Arc<ScreenerService>,
        feature_flags_service: FeatureFlagsService,
        context_key: Option<ContextKey>,
    ) -> Self {
        SpendRuleSet::Sweep {
            rules: vec![
                Box::new(AddressScreeningRule::new(
                    screener_service,
                    feature_flags_service,
                    account,
                    source_keyset.network.into(),
                    context_key,
                )),
                Box::new(AllPsbtInputsBelongToWalletRuleV2::new(source_keyset)),
                Box::new(AllPsbtOutputsBelongToWalletRule::new(destination_wallet)),
            ],
        }
    }

    #[instrument(skip(self, psbt))]
    pub fn check_spend_rules(&self, psbt: &Psbt) -> Result<(), Vec<SpendRuleCheckError>> {
        let rules = match self {
            SpendRuleSet::MobilePay { transaction, rules } => {
                // A txid does not bind input values or output ownership metadata. Compare the
                // complete borrowed PSBT before using its precomputed amounts in any rule.
                if transaction.psbt() != psbt {
                    return Err(vec![SpendRuleCheckError::BdkUtils(
                        "PSBT does not match the transaction used to calculate wallet debit"
                            .to_owned(),
                    )]);
                }
                if matches!(
                    transaction.debit(),
                    Err(SpendRuleCheckError::PsbtInputsDontBelongToOriginWallet)
                ) {
                    crate::metrics::MOBILE_PAY_INPUTS_DO_NOT_BELONG_TO_SELF.add(1, &[]);
                }
                rules
            }
            SpendRuleSet::Sweep { rules } => rules,
            #[cfg(test)]
            SpendRuleSet::Test { rules } => rules,
        };
        let errors: Vec<SpendRuleCheckError> = rules
            .iter()
            .map(|p| p.check_transaction(psbt))
            .filter(|p| p.is_err())
            .map(|p| p.unwrap_err())
            .collect();
        if errors.is_empty() {
            Ok(())
        } else {
            Err(errors)
        }
    }
}

#[cfg(test)]
pub mod test {
    use std::collections::BTreeMap;
    use std::str::FromStr;

    use bdk_utils::bdk::bitcoin::absolute::LockTime;
    use bdk_utils::bdk::bitcoin::psbt::raw::ProprietaryKey;
    use bdk_utils::bdk::bitcoin::psbt::Psbt;
    use bdk_utils::bdk::bitcoin::secp256k1::{PublicKey, Scalar, Secp256k1, SecretKey};
    use bdk_utils::bdk::bitcoin::transaction::Version;
    use bdk_utils::bdk::bitcoin::{Amount, ScriptBuf, Transaction, TxIn, TxOut};
    use bdk_utils::bdk::miniscript::Descriptor;
    use bdk_utils::bdk::KeychainKind;
    use bdk_utils::bdk::{Update, Wallet};
    use bdk_utils::{
        AttributableWallet, PsbtWithDerivation, PROPRIETARY_KEY_PREFIX, PROPRIETARY_KEY_SUBTYPE,
    };
    use types::account::bitcoin::Network as AccountNetwork;
    use types::account::spending::PrivateMultiSigSpendingKeyset;

    use crate::spend_rules::errors::SpendRuleCheckError;
    use crate::spend_rules::{Rule, SpendRuleSet};
    use rstest::rstest;

    pub(crate) fn private_transaction<'a>(
        keyset: &PrivateMultiSigSpendingKeyset,
        psbt: &'a Psbt,
    ) -> crate::entities::MobilePayTransaction<'a> {
        crate::entities::MobilePayTransaction::new(
            &bdk_utils::ChaincodeDelegationCollaboratorWallet::from(keyset.clone()),
            psbt,
        )
    }

    #[rstest]
    fn precomputed_amounts_require_the_complete_matching_psbt(
        #[values(false, true)] input_value: bool,
    ) {
        let (keyset, psbt) = private_wallet_psbt_without_change(50_000, 1_000);
        let rules = SpendRuleSet::MobilePay {
            transaction: private_transaction(&keyset, &psbt),
            rules: vec![],
        };
        assert!(rules.check_spend_rules(&psbt.clone()).is_ok());
        let mut altered = psbt.clone();
        if input_value {
            altered.inputs[0].witness_utxo.as_mut().unwrap().value = Amount::from_sat(50_001);
        } else {
            altered.outputs[0].witness_script = Some(ScriptBuf::new());
        }
        assert_eq!(
            psbt.unsigned_tx.compute_txid(),
            altered.unsigned_tx.compute_txid()
        );
        assert!(rules.check_spend_rules(&altered).is_err());
    }

    fn gen_descriptor(idx: u32) -> (String, String) {
        let receive_descriptor = format!("wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/{idx}/{}/*)", 0);
        let change_descriptor = format!("wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/{idx}/{}/*)", 1);
        (receive_descriptor, change_descriptor)
    }

    pub(crate) fn get_funded_wallet(wallet_idx: u32) -> Wallet {
        let (receive, change) = gen_descriptor(wallet_idx);
        let mut wallet = bdk_utils::bdk::test_utils::get_funded_wallet(&receive, &change).0;

        // Derive more addresses to be able to apply the update
        wallet
            .reveal_addresses_to(KeychainKind::External, 1000)
            .for_each(drop);
        wallet
            .reveal_addresses_to(KeychainKind::Internal, 1000)
            .for_each(drop);

        let mut last_active_indices = BTreeMap::new();

        for (keychain, _) in wallet.keychains() {
            if let Some(index) = wallet.spk_index().last_revealed_index(keychain) {
                last_active_indices.insert(keychain, index);
            }
        }
        let update = Update {
            last_active_indices,
            ..Update::default()
        };
        wallet.apply_update(update).expect("Failed to apply update");
        wallet
    }

    pub(crate) fn omit_wallet_owned_outputs(wallet: &Wallet, psbt: &mut Psbt) {
        let mut output_index = 0;
        while output_index < psbt.outputs.len() {
            let output = psbt
                .get_output_spk_and_derivation(output_index)
                .expect("PSBT output metadata should exist");
            if wallet
                .is_my_psbt_address(&output)
                .expect("PSBT output should be attributable")
            {
                psbt.outputs.remove(output_index);
                psbt.unsigned_tx.output.remove(output_index);
            } else {
                output_index += 1;
            }
        }
    }

    pub(crate) fn private_wallet_psbt_without_change(
        input_value: u64,
        external_output_value: u64,
    ) -> (PrivateMultiSigSpendingKeyset, Psbt) {
        let secp = Secp256k1::new();
        let app_secret = SecretKey::from_slice(&[1; 32]).expect("valid app secret key");
        let hardware_secret = SecretKey::from_slice(&[2; 32]).expect("valid hardware secret key");
        let server_secret = SecretKey::from_slice(&[3; 32]).expect("valid server secret key");
        let app_pub = PublicKey::from_secret_key(&secp, &app_secret);
        let hardware_pub = PublicKey::from_secret_key(&secp, &hardware_secret);
        let server_pub = PublicKey::from_secret_key(&secp, &server_secret);
        let tweak = Scalar::from_be_bytes({
            let mut bytes = [0u8; 32];
            bytes[31] = 1;
            bytes
        })
        .expect("valid tweak");

        let tweaked_keys = [app_pub, hardware_pub, server_pub]
            .map(|key| key.add_exp_tweak(&secp, &tweak).expect("valid tweaked key"));
        let descriptor = Descriptor::new_wsh_sortedmulti(2, tweaked_keys.to_vec())
            .expect("valid private descriptor");

        let mut psbt = Psbt::from_unsigned_tx(Transaction {
            version: Version::TWO,
            lock_time: LockTime::ZERO,
            input: vec![TxIn::default()],
            output: vec![TxOut {
                value: Amount::from_sat(external_output_value),
                script_pubkey: ScriptBuf::new(),
            }],
        })
        .expect("valid unsigned transaction");
        psbt.inputs[0].witness_utxo = Some(TxOut {
            value: Amount::from_sat(input_value),
            script_pubkey: descriptor.script_pubkey(),
        });
        psbt.inputs[0].witness_script = Some(descriptor.explicit_script().unwrap());
        for key in [app_pub, hardware_pub, server_pub] {
            psbt.inputs[0].proprietary.insert(
                ProprietaryKey {
                    prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
                    subtype: PROPRIETARY_KEY_SUBTYPE,
                    key: key.serialize().to_vec(),
                },
                tweak.to_be_bytes().to_vec(),
            );
        }

        (
            PrivateMultiSigSpendingKeyset::new(
                AccountNetwork::BitcoinSignet,
                app_pub,
                hardware_pub,
                server_pub,
                "integrity_sig".to_string(),
                None,
            ),
            psbt,
        )
    }

    pub struct TestRule {
        pub fail_with_error: Option<SpendRuleCheckError>,
    }

    impl Rule for TestRule {
        fn check_transaction(&self, _psbt: &Psbt) -> Result<(), SpendRuleCheckError> {
            if let Some(ref error) = self.fail_with_error {
                Err(error.clone())
            } else {
                Ok(())
            }
        }
    }

    impl SpendRuleSet<'_> {
        pub fn test(rules: Vec<TestRule>) -> Self {
            SpendRuleSet::Test {
                rules: rules
                    .into_iter()
                    .map(|r| Box::new(r) as Box<dyn Rule>)
                    .collect(),
            }
        }
    }

    #[rstest(
        rules,
        expected_errors,
        case(
            vec![
                TestRule { fail_with_error: None },
                TestRule { fail_with_error: None },
            ],
            None
        ),
        case(
            vec![
                TestRule { fail_with_error: Some(SpendRuleCheckError::OutputsDontBelongToDestinationWallet) },
            ],
            Some(vec![SpendRuleCheckError::OutputsDontBelongToDestinationWallet])
        ),
        case(
            vec![
                TestRule { fail_with_error: Some(SpendRuleCheckError::OutputsDontBelongToDestinationWallet) },
                TestRule { fail_with_error: None },
                TestRule { fail_with_error: Some(SpendRuleCheckError::InputsOutputsBelongToSanctionedIndividuals) },
            ],
            Some(vec![SpendRuleCheckError::OutputsDontBelongToDestinationWallet, SpendRuleCheckError::InputsOutputsBelongToSanctionedIndividuals])
        )
    )]
    fn test_check_spend_rules(
        rules: Vec<TestRule>,
        expected_errors: Option<Vec<SpendRuleCheckError>>,
    ) {
        // Arrange
        let spend_rule_set = SpendRuleSet::test(rules);
        let psbt = Psbt::from_str("cHNidP8BAHUCAAAAASaBcTce3/KF6Tet7qSze3gADAVmy7OtZGQXE8pCFxv2AAAAAAD+////AtPf9QUAAAAAGXapFNDFmQPFusKGh2DpD9UhpGZap2UgiKwA4fUFAAAAABepFDVF5uM7gyxHBQ8k0+65PJwDlIvHh7MuEwAAAQD9pQEBAAAAAAECiaPHHqtNIOA3G7ukzGmPopXJRjr6Ljl/hTPMti+VZ+UBAAAAFxYAFL4Y0VKpsBIDna89p95PUzSe7LmF/////4b4qkOnHf8USIk6UwpyN+9rRgi7st0tAXHmOuxqSJC0AQAAABcWABT+Pp7xp0XpdNkCxDVZQ6vLNL1TU/////8CAMLrCwAAAAAZdqkUhc/xCX/Z4Ai7NK9wnGIZeziXikiIrHL++E4sAAAAF6kUM5cluiHv1irHU6m80GfWx6ajnQWHAkcwRAIgJxK+IuAnDzlPVoMR3HyppolwuAJf3TskAinwf4pfOiQCIAGLONfc0xTnNMkna9b7QPZzMlvEuqFEyADS8vAtsnZcASED0uFWdJQbrUqZY3LLh+GFbTZSYG2YVi/jnF6efkE/IQUCSDBFAiEA0SuFLYXc2WHS9fSrZgZU327tzHlMDDPOXMMJ/7X85Y0CIGczio4OFyXBl/saiK9Z9R5E5CVbIBZ8hoQDHAXR8lkqASECI7cr7vCWXRC+B3jv7NYfysb3mk6haTkzgHNEZPhPKrMAAAAAAAAA").expect("Failed to parse PSBT");

        // Act
        let result = spend_rule_set.check_spend_rules(&psbt);

        // Assert
        match expected_errors {
            None => {
                assert!(result.is_ok());
            }
            Some(expected) => {
                assert!(result.is_err());
                let errors = result.unwrap_err();
                assert_eq!(errors.len(), expected.len());
                for expected_error in expected {
                    assert!(errors.contains(&expected_error));
                }
            }
        }
    }
}
