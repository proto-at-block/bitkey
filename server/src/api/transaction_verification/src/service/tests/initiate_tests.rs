use rstest::rstest;

use bdk_utils::bdk::bitcoin::psbt::Psbt;
use bdk_utils::bdk::bitcoin::{Amount, FeeRate, ScriptBuf};
use bdk_utils::bdk::test_utils::get_funded_wallet;
use bdk_utils::bdk::{KeychainKind, Wallet};
use exchange_rate::currency_conversion::sats_for;
use exchange_rate::service::Service as ExchangeRateService;
use feature_flags::flag::ContextKey;
use std::collections::HashMap;
use types::account::entities::TransactionVerificationPolicy;
use types::account::money::Money;
use types::currencies::CurrencyCode::USD;
use types::exchange_rate::local_rate_provider::LocalRateProvider;
use types::transaction_verification::entities::BitcoinDisplayUnit::Satoshi;
use types::transaction_verification::service::{
    InitiateVerificationResultDiscriminants, StaticWalletProvider, VerificationWalletProvider,
};

use super::setup_account_with_transaction_verification_policy;
use crate::error::TransactionVerificationError;
use crate::service::tests::{
    construct_test_transaction_verification_service,
    construct_test_transaction_verification_service_with,
};
use screener::screening::SANCTION_TEST_FLAG_KEY;

#[rstest]
#[case::with_policy_never(
    Some(TransactionVerificationPolicy::Never),
    false,
    Ok(InitiateVerificationResultDiscriminants::SignedWithoutVerification)
)]
#[case::without_prompt_user(
    Some(TransactionVerificationPolicy::Always),
    false,
    Ok(InitiateVerificationResultDiscriminants::VerificationRequired)
)]
#[case::prompt_user(
    Some(TransactionVerificationPolicy::Always),
    true,
    Ok(InitiateVerificationResultDiscriminants::VerificationRequested)
)]
#[tokio::test]
async fn test_initiate_verification(
    #[case] policy: Option<TransactionVerificationPolicy>,
    #[case] should_prompt_user: bool,
    #[case] expected_result: Result<
        InitiateVerificationResultDiscriminants,
        TransactionVerificationError,
    >,
) {
    let service = construct_test_transaction_verification_service().await;
    let account = setup_account_with_transaction_verification_policy(policy).await;

    let (mut source_wallet, app_dpub) = funded_source_wallet();
    let mut destination_wallet = get_funded_wallet("wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/2/*)", "wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/3/*)").0;
    let destination_address = destination_wallet
        .reveal_next_address(KeychainKind::External)
        .address;
    let network = source_wallet.network();
    let psbt = make_psbt(
        &mut source_wallet,
        destination_address.script_pubkey(),
        1_000,
    );
    let result = service
        .initiate(
            &account,
            VerificationWalletProvider::Static(StaticWalletProvider {
                wallet: source_wallet,
                app_dpub,
            }),
            psbt,
            network,
            USD,
            Satoshi,
            should_prompt_user,
            None,
            false,
        )
        .await;

    if let Ok(r) = result {
        let discriminate = InitiateVerificationResultDiscriminants::from(r);
        assert_eq!(discriminate, expected_result.unwrap());
    } else {
        let actual_err = result.err().unwrap();
        let expected_err = expected_result.err().unwrap();

        assert_eq!(actual_err.to_string(), expected_err.to_string());
    }
}

#[rstest]
#[case::at_threshold(0, Ok(InitiateVerificationResultDiscriminants::VerificationRequired))]
#[case::below_threshold(-1, Ok(InitiateVerificationResultDiscriminants::SignedWithoutVerification))]
#[tokio::test]
async fn test_psbt_threshold(
    #[case] threshold_offset: i64,
    #[case] expected_result: Result<
        InitiateVerificationResultDiscriminants,
        TransactionVerificationError,
    >,
) {
    // The LocalProvider's exchange rate is hardcoded LOCAL_ONE_BTC_IN_FIAT

    use bdk_utils::bdk::KeychainKind;
    let threshold = Money {
        amount: 1000,
        currency_code: USD,
    };
    let threshold_sats = sats_for(
        &ExchangeRateService::new(),
        LocalRateProvider::new(),
        &threshold,
    )
    .await
    .unwrap();
    let service = construct_test_transaction_verification_service().await;
    let account = setup_account_with_transaction_verification_policy(Some(
        TransactionVerificationPolicy::Threshold(threshold),
    ))
    .await;

    let (mut source_wallet, app_dpub) = funded_source_wallet();
    let network = source_wallet.network();
    let mut destination_wallet = get_funded_wallet("wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/2/*)", "wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/3/*)").0;
    let destination_address = destination_wallet
        .reveal_next_address(KeychainKind::External)
        .address;
    // Choose the recipient amount so the wallet debit (recipient plus miner fee), rather than the
    // recipient amount alone, lands exactly at the requested threshold offset.
    let fee_probe = make_psbt(
        &mut source_wallet,
        destination_address.script_pubkey(),
        threshold_sats,
    )
    .fee()
    .unwrap()
    .to_sat();
    let sats_to_send = (threshold_sats as i64 - fee_probe as i64 + threshold_offset) as u64;
    let psbt = make_psbt(
        &mut source_wallet,
        destination_address.script_pubkey(),
        sats_to_send,
    );
    let debit = bdk_utils::get_wallet_debit_for_psbt(source_wallet.as_ref(), &psbt).unwrap();
    assert_eq!(
        debit.total_amount as i64,
        threshold_sats as i64 + threshold_offset
    );

    let result = service
        .initiate(
            &account,
            VerificationWalletProvider::Static(StaticWalletProvider {
                wallet: source_wallet,
                app_dpub,
            }),
            psbt,
            network,
            USD,
            Satoshi,
            false,
            None,
            false,
        )
        .await;

    if let Ok(r) = result {
        let discriminate = InitiateVerificationResultDiscriminants::from(r);
        assert_eq!(discriminate, expected_result.unwrap());
    } else {
        let actual_err = result.err().unwrap();
        let expected_err = expected_result.err().unwrap();

        assert_eq!(actual_err.to_string(), expected_err.to_string());
    }
}

#[tokio::test]
async fn initiate_rejects_blocked_addresses() {
    let feature_flags_service =
        feature_flags::config::Config::new_with_overrides(Default::default())
            .to_service()
            .await
            .unwrap();
    let service =
        construct_test_transaction_verification_service_with(true, feature_flags_service).await;
    let account = setup_account_with_transaction_verification_policy(None).await;

    let (mut source_wallet, app_dpub) = funded_source_wallet();
    let mut destination_wallet = get_funded_wallet("wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/2/*)", "wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/3/*)").0;
    let destination_address = destination_wallet
        .reveal_next_address(KeychainKind::External)
        .address;
    let network = source_wallet.network();
    let psbt = make_psbt(
        &mut source_wallet,
        destination_address.script_pubkey(),
        1_000,
    );

    let result = service
        .initiate(
            &account,
            VerificationWalletProvider::Static(StaticWalletProvider {
                wallet: source_wallet,
                app_dpub,
            }),
            psbt,
            network,
            USD,
            Satoshi,
            true,
            None,
            false,
        )
        .await;

    assert!(matches!(
        result,
        Err(TransactionVerificationError::InputsOutputsBelongToSanctionedIndividuals)
    ));
}

#[tokio::test]
async fn initiate_rejects_blocked_addresses_via_flag() {
    let feature_flags_service =
        feature_flags::config::Config::new_with_overrides(HashMap::from([(
            SANCTION_TEST_FLAG_KEY.to_string(),
            true.to_string(),
        )]))
        .to_service()
        .await
        .unwrap();
    let service =
        construct_test_transaction_verification_service_with(false, feature_flags_service).await;
    let account = setup_account_with_transaction_verification_policy(None).await;

    let (mut source_wallet, app_dpub) = funded_source_wallet();
    let mut destination_wallet = get_funded_wallet("wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/2/*)", "wpkh([c258d2e4/84h/1h/0h]tpubDDYkZojQFQjht8Tm4jsS3iuEmKjTiEGjG6KnuFNKKJb5A6ZUCUZKdvLdSDWofKi4ToRCwb9poe1XdqfUnP4jaJjCB2Zwv11ZLgSbnZSNecE/3/*)").0;
    let destination_address = destination_wallet
        .reveal_next_address(KeychainKind::External)
        .address;
    let network = source_wallet.network();
    let psbt = make_psbt(
        &mut source_wallet,
        destination_address.script_pubkey(),
        1_000,
    );

    let result = service
        .initiate(
            &account,
            VerificationWalletProvider::Static(StaticWalletProvider {
                wallet: source_wallet,
                app_dpub,
            }),
            psbt,
            network,
            USD,
            Satoshi,
            true,
            Some(ContextKey::Account(
                "accountid".to_string(),
                Default::default(),
            )),
            false,
        )
        .await;

    assert!(matches!(
        result,
        Err(TransactionVerificationError::InputsOutputsBelongToSanctionedIndividuals)
    ));
}

#[tokio::test]
async fn initiate_rejects_invalid_script_pubkeys() {
    let feature_flags_service =
        feature_flags::config::Config::new_with_overrides(Default::default())
            .to_service()
            .await
            .unwrap();
    let service =
        construct_test_transaction_verification_service_with(false, feature_flags_service).await;
    let account = setup_account_with_transaction_verification_policy(None).await;
    let (mut source_wallet, app_dpub) = funded_source_wallet();
    let network = source_wallet.network();
    let invalid_script = ScriptBuf::from_hex("001161458e330389cd0437ee9fe3641d70cc18").unwrap();
    let mut builder = source_wallet.build_tx();
    builder
        .add_recipient(invalid_script, Amount::from_sat(1_000))
        .fee_rate(FeeRate::from_sat_per_vb(5).expect("Invalid fee rate"));
    let psbt = builder.finish().unwrap();

    let result = service
        .initiate(
            &account,
            VerificationWalletProvider::Static(StaticWalletProvider {
                wallet: source_wallet,
                app_dpub,
            }),
            psbt,
            network,
            USD,
            Satoshi,
            true,
            None,
            false,
        )
        .await;

    assert!(matches!(
        result,
        Err(TransactionVerificationError::InvalidScriptPubKeys)
    ));
}

fn make_psbt(wallet: &mut Wallet, recipient: ScriptBuf, sats: u64) -> Psbt {
    let mut builder = wallet.build_tx();
    builder
        .add_recipient(recipient, Amount::from_sat(sats))
        .fee_rate(FeeRate::from_sat_per_vb(5).expect("Invalid fee rate"));

    let mut psbt = builder.finish().unwrap();
    wallet
        .sign(
            &mut psbt,
            bdk_utils::bdk::SignOptions {
                try_finalize: false,
                ..Default::default()
            },
        )
        .unwrap();
    psbt
}

fn funded_source_wallet() -> (Box<Wallet>, bdk_utils::bdk::miniscript::DescriptorPublicKey) {
    use bdk_utils::bdk::bitcoin::{
        bip32::{Xpriv, Xpub},
        secp256k1::Secp256k1,
        Network,
    };
    // Pending requests are indexed by txid, so each test needs distinct funding scripts.
    let seed: [u8; 32] = bdk_utils::bdk::bitcoin::secp256k1::rand::random();
    let xprv = Xpriv::new_master(Network::Signet, &seed).unwrap();
    let xpub = Xpub::from_priv(&Secp256k1::new(), &xprv);
    let wallet = get_funded_wallet(&format!("wpkh({xprv}/0/*)"), &format!("wpkh({xprv}/1/*)")).0;
    (Box::new(wallet), format!("{xpub}/*").parse().unwrap())
}
