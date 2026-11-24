use std::sync::Arc;

use crate::{
    repository::TransactionVerificationRepository,
    service::{mock::MockGrantService, Config, Service},
};

use account::service::tests::{
    construct_test_account_service, create_full_account_for_test, generate_test_authkeys,
};
use account::service::FetchAccountInput;
use bdk_utils::bdk::bitcoin::psbt::Psbt;
use database::ddb::{Config as DDBConfig, Repository};
use exchange_rate::service::Service as ExchangeRateService;
use feature_flags::service::Service as FeatureFlagsService;
use http_server::config;
use notification::service::tests::construct_test_notification_service;
use screener::screening::{SanctionsScreener, SanctionsScreenerError};
use types::{
    account::{
        bitcoin::Network,
        entities::{FullAccount, TransactionVerificationPolicy},
    },
    currencies::CurrencyCode,
    transaction_verification::entities::{BitcoinDisplayUnit, TransactionVerification},
};

pub async fn construct_test_transaction_verification_service() -> Service {
    let feature_flags_service =
        feature_flags::config::Config::new_with_overrides(Default::default())
            .to_service()
            .await
            .expect("construct feature flags service");

    construct_test_transaction_verification_service_with(false, feature_flags_service).await
}

pub async fn construct_test_transaction_verification_service_with(
    should_block_transaction: bool,
    feature_flags_service: FeatureFlagsService,
) -> Service {
    let profile = Some("test");
    let ddb_config = config::extract::<DDBConfig>(profile).expect("extract ddb config");
    let ddb_connection = ddb_config.to_connection().await;
    let account_service = construct_test_account_service().await;
    let notification_service = construct_test_notification_service().await;
    let mock_grant_service = MockGrantService::new();
    let transaction_verification_repository =
        TransactionVerificationRepository::new(ddb_connection.clone());
    let screener_service = TestSanctionsService {
        should_block_transaction,
    };

    Service::new(
        config::extract::<Config>(profile).expect("extract tx verify config"),
        transaction_verification_repository,
        account_service,
        ExchangeRateService::new(),
        notification_service,
        Arc::new(mock_grant_service),
        feature_flags_service,
        Arc::new(screener_service),
    )
}

pub async fn setup_account_with_transaction_verification_policy(
    policy: Option<TransactionVerificationPolicy>,
) -> FullAccount {
    let account_service = construct_test_account_service().await;
    let auth = generate_test_authkeys();
    let account =
        create_full_account_for_test(&account_service, Network::BitcoinSignet, &auth.into()).await;
    if let Some(policy) = policy {
        account_service
            .put_transaction_verification_policy(&account.id, policy)
            .await
            .unwrap();
    }
    account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account.id,
        })
        .await
        .expect("fetch account with updated policy")
}

// Helper to set up transaction verification data
pub(crate) async fn setup_test_verification(
    service: &Service,
) -> (TransactionVerification, String, String) {
    let fixture = psbt_authentication_tests::signed_fixture(false);
    let account = psbt_authentication_tests::account_for_fixture(service, &fixture, None).await;

    // Create a transaction verification
    let tx_verification = TransactionVerification::new_pending(
        &account.id,
        fixture.psbt,
        CurrencyCode::USD,
        BitcoinDisplayUnit::Satoshi,
        false,
    );

    // Extract tokens
    let (_, confirmation_token, cancellation_token) = match &tx_verification {
        TransactionVerification::Pending(pending) => (
            pending.web_auth_token.clone(),
            pending.confirmation_token.clone(),
            pending.cancellation_token.clone(),
        ),
        _ => panic!("Expected a pending transaction verification"),
    };

    // Save it
    service.repo.persist(&tx_verification).await.unwrap();

    (tx_verification, confirmation_token, cancellation_token)
}

#[cfg(test)]
mod cancel_tests;

#[cfg(test)]
mod initiate_tests;

#[cfg(test)]
mod verification_tests;

#[cfg(test)]
mod psbt_authentication_tests;

#[derive(Clone)]
struct TestSanctionsService {
    should_block_transaction: bool,
}

impl SanctionsScreener for TestSanctionsService {
    fn should_block_transaction(
        &self,
        _account: &types::account::entities::Account,
        _addresses: &[String],
    ) -> Result<bool, SanctionsScreenerError> {
        Ok(self.should_block_transaction)
    }
}
