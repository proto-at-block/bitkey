use super::*;
use account::service::CreateAccountAndKeysetsInput;
use bdk_utils::bdk::bitcoin::{
    absolute::LockTime,
    bip32::{ChildNumber, DerivationPath, Xpriv, Xpub},
    ecdsa,
    hashes::Hash,
    psbt::raw::ProprietaryKey,
    secp256k1::{Scalar, Secp256k1, SecretKey},
    sighash::{EcdsaSighashType, SighashCache},
    transaction::Version,
    Amount, OutPoint, PublicKey, ScriptBuf, Transaction, TxIn, TxOut, Txid,
};
use bdk_utils::bdk::miniscript::Descriptor;
use bdk_utils::{PROPRIETARY_KEY_PREFIX, PROPRIETARY_KEY_SUBTYPE};
use rstest::rstest;
use std::sync::atomic::{AtomicUsize, Ordering};
use types::account::{
    entities::Keyset,
    identifiers::{AccountId, AuthKeysId, KeysetId},
    money::Money,
    spending::SpendingKeyset,
};
use types::transaction_verification::{
    entities::BitcoinDisplayUnit::Satoshi,
    service::{
        DescriptorKeysetWalletProvider, PrivateKeysetWalletProvider, TransactionVerificationWallet,
        VerificationWalletProvider,
    },
};

#[derive(Default)]
struct CountingGrantService {
    calls: AtomicUsize,
    inner: MockGrantService,
}

#[async_trait::async_trait]
impl wsm_rust_client::GrantService for CountingGrantService {
    async fn approve_psbt(
        &self,
        psbt: &str,
        hw_auth_public_key: bdk_utils::bdk::bitcoin::secp256k1::PublicKey,
    ) -> Result<wsm_common::messages::api::TransactionVerificationGrant, wsm_rust_client::Error>
    {
        self.calls.fetch_add(1, Ordering::SeqCst);
        self.inner.approve_psbt(psbt, hw_auth_public_key).await
    }
}

async fn service_with_grant_counter() -> (Service, Arc<CountingGrantService>) {
    let mut service = construct_test_transaction_verification_service().await;
    let grants = Arc::new(CountingGrantService::default());
    service.grant_service = grants.clone();
    (service, grants)
}

pub(super) struct SignedFixture {
    pub keyset: SpendingKeyset,
    pub psbt: Psbt,
    app_secret: SecretKey,
    hardware_secret: SecretKey,
}

impl SignedFixture {
    pub fn provider(&self) -> VerificationWalletProvider {
        match &self.keyset {
            SpendingKeyset::LegacyMultiSig(keyset) => DescriptorKeysetWalletProvider::new(
                keyset.clone().into(),
                account::service::tests::default_electrum_rpc_uris(),
            )
            .into(),
            SpendingKeyset::PrivateMultiSig(keyset) => {
                PrivateKeysetWalletProvider::new(keyset.clone()).into()
            }
        }
    }

    fn sign(&mut self) {
        let secp = Secp256k1::new();
        let mut cache = SighashCache::new(&self.psbt.unsigned_tx);
        for index in 0..self.psbt.inputs.len() {
            let (message, _) = self.psbt.sighash_ecdsa(index, &mut cache).unwrap();
            self.psbt.inputs[index].partial_sigs.clear();
            self.psbt.inputs[index].partial_sigs.insert(
                PublicKey::new(self.app_secret.public_key(&secp)),
                ecdsa::Signature::sighash_all(secp.sign_ecdsa(&message, &self.app_secret)),
            );
        }
    }
}

/// Independent test construction: real app signatures, wallet-owned native P2WSH prevouts,
/// and witness-only metadata so no full previous transaction can mask the reported attack.
pub(super) fn signed_fixture(private: bool) -> SignedFixture {
    let secp = Secp256k1::new();
    let roots = [1u8, 2, 3].map(|seed| {
        Xpriv::new_master(bdk_utils::bdk::bitcoin::Network::Signet, &[seed; 32]).unwrap()
    });
    let xpubs = roots.map(|key| Xpub::from_priv(&secp, &key));
    let path: DerivationPath = vec![
        ChildNumber::Normal { index: 0 },
        ChildNumber::Normal { index: 0 },
    ]
    .into();
    let tweak = Scalar::from_be_bytes([1; 32]).unwrap();
    let secrets = roots.map(|key| {
        if private {
            key.private_key.add_tweak(&tweak).unwrap()
        } else {
            key.derive_priv(&secp, &path).unwrap().private_key
        }
    });
    let keys = secrets.map(|secret| secret.public_key(&secp));
    let keyset = if private {
        SpendingKeyset::new_private_multi_sig(
            Network::BitcoinSignet,
            xpubs[0].public_key,
            xpubs[1].public_key,
            xpubs[2].public_key,
            String::new(),
            None,
        )
    } else {
        let dpub = |index: usize| format!("{}/*", xpubs[index]).parse().unwrap();
        SpendingKeyset::new_legacy_multi_sig(Network::BitcoinSignet, dpub(0), dpub(1), dpub(2))
    };
    let descriptor = Descriptor::new_wsh_sortedmulti(2, keys.to_vec()).unwrap();
    let mut psbt = Psbt::from_unsigned_tx(Transaction {
        version: Version::TWO,
        lock_time: LockTime::ZERO,
        input: vec![TxIn {
            previous_output: OutPoint {
                txid: Txid::from_byte_array(bdk_utils::bdk::bitcoin::secp256k1::rand::random()),
                vout: 0,
            },
            ..Default::default()
        }],
        output: vec![TxOut {
            value: Amount::from_sat(1_000),
            script_pubkey: ScriptBuf::from_hex("00140909090909090909090909090909090909090909")
                .unwrap(),
        }],
    })
    .unwrap();
    psbt.inputs[0].witness_utxo = Some(TxOut {
        value: Amount::from_sat(1_000_000),
        script_pubkey: descriptor.script_pubkey(),
    });
    psbt.inputs[0].witness_script = Some(descriptor.explicit_script().unwrap());
    for role in 0..3 {
        psbt.inputs[0]
            .bip32_derivation
            .insert(keys[role], (xpubs[role].fingerprint(), path.clone()));
        if private {
            psbt.inputs[0].proprietary.insert(
                ProprietaryKey {
                    prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
                    subtype: PROPRIETARY_KEY_SUBTYPE,
                    key: xpubs[role].public_key.serialize().to_vec(),
                },
                tweak.to_be_bytes().to_vec(),
            );
        }
    }
    let mut fixture = SignedFixture {
        keyset,
        psbt,
        app_secret: secrets[0],
        hardware_secret: secrets[1],
    };
    fixture.sign();
    fixture
}

pub(super) async fn account_for_fixture(
    service: &Service,
    fixture: &SignedFixture,
    policy: Option<TransactionVerificationPolicy>,
) -> FullAccount {
    let account = service
        .account_service
        .create_account_and_keysets(CreateAccountAndKeysetsInput {
            account_id: AccountId::gen().unwrap(),
            network: Network::BitcoinSignet,
            keyset_id: KeysetId::gen().unwrap(),
            auth_key_id: AuthKeysId::gen().unwrap(),
            keyset: Keyset {
                auth: generate_test_authkeys().into(),
                spending: fixture.keyset.clone(),
            },
            is_test_account: true,
            hardware_verification_required: false,
        })
        .await
        .unwrap();
    if let Some(policy) = policy {
        service
            .account_service
            .put_transaction_verification_policy(&account.id, policy)
            .await
            .unwrap();
    }
    service
        .account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account.id,
        })
        .await
        .unwrap()
}

fn threshold() -> TransactionVerificationPolicy {
    TransactionVerificationPolicy::Threshold(Money {
        amount: 10_000,
        currency_code: CurrencyCode::BTC,
    })
}

#[rstest]
#[case::threshold(Some(threshold()))]
#[case::always(Some(TransactionVerificationPolicy::Always))]
#[case::never(Some(TransactionVerificationPolicy::Never))]
#[case::unset(None)]
#[tokio::test]
async fn altered_input_value_is_rejected_before_approval_or_persistence(
    #[values(false, true)] private: bool,
    #[values(false, true)] prompt: bool,
    #[case] policy: Option<TransactionVerificationPolicy>,
) {
    let (service, grants) = service_with_grant_counter().await;
    let fixture = signed_fixture(private);
    let account = account_for_fixture(&service, &fixture, policy).await;
    let mut altered = fixture.psbt.clone();
    altered.inputs[0].witness_utxo.as_mut().unwrap().value = Amount::from_sat(1_100);
    // Keeping the signature bytes is exactly what preserves the old grant commitment.
    assert_eq!(
        altered.inputs[0].partial_sigs,
        fixture.psbt.inputs[0].partial_sigs
    );
    let result = service
        .initiate(
            &account,
            fixture.provider(),
            altered.clone(),
            bdk_utils::bdk::bitcoin::Network::Signet,
            CurrencyCode::USD,
            Satoshi,
            prompt,
            None,
            false,
        )
        .await;
    assert!(
        matches!(
            result,
            Err(crate::error::TransactionVerificationError::BdkUtils(
                bdk_utils::error::BdkUtilError::InvalidPsbtAppSignature
            ))
        ),
        "{result:?}"
    );
    assert!(service
        .repo
        .fetch_pending_by_txid(&altered.unsigned_tx.compute_txid())
        .await
        .unwrap()
        .is_none());
    assert_eq!(grants.calls.load(Ordering::SeqCst), 0);
}

#[rstest]
#[tokio::test]
async fn valid_signed_amounts_preserve_threshold_behavior(#[values(false, true)] private: bool) {
    use types::transaction_verification::service::InitiateVerificationResult;
    let (service, grants) = service_with_grant_counter().await;
    let mut fixture = signed_fixture(private);
    let account = account_for_fixture(&service, &fixture, Some(threshold())).await;
    let result = service
        .initiate(
            &account,
            fixture.provider(),
            fixture.psbt.clone(),
            bdk_utils::bdk::bitcoin::Network::Signet,
            CurrencyCode::USD,
            Satoshi,
            false,
            None,
            false,
        )
        .await
        .unwrap();
    assert!(matches!(
        result,
        InitiateVerificationResult::VerificationRequired
    ));
    fixture.psbt.inputs[0].witness_utxo.as_mut().unwrap().value = Amount::from_sat(2_000);
    fixture.sign();
    let result = service
        .initiate(
            &account,
            fixture.provider(),
            fixture.psbt.clone(),
            bdk_utils::bdk::bitcoin::Network::Signet,
            CurrencyCode::USD,
            Satoshi,
            false,
            None,
            false,
        )
        .await
        .unwrap();
    assert!(matches!(
        result,
        InitiateVerificationResult::SignedWithoutVerification { .. }
    ));
    assert_eq!(grants.calls.load(Ordering::SeqCst), 1);
}

#[rstest]
#[tokio::test]
async fn altered_stored_value_cannot_be_disclosed_or_confirmed(
    #[values(false, true)] private: bool,
) {
    use types::transaction_verification::service::TransactionVerificationWallet;
    let (service, grants) = service_with_grant_counter().await;
    let fixture = signed_fixture(private);
    let account = account_for_fixture(
        &service,
        &fixture,
        Some(TransactionVerificationPolicy::Always),
    )
    .await;
    let mut altered = fixture.psbt.clone();
    altered.inputs[0].witness_utxo.as_mut().unwrap().value = Amount::from_sat(1_100);
    assert!(TransactionVerificationWallet::verified_for_account(&account, &altered).is_err());
    let request = TransactionVerification::new_pending(
        &account.id,
        altered,
        CurrencyCode::USD,
        Satoshi,
        false,
    );
    let TransactionVerification::Pending(pending) = &request else {
        unreachable!()
    };
    service.repo.persist(&request).await.unwrap();
    // Exercise the actual secure-site handler: invalid values must fail before rendering.
    let page = crate::routes::get_transaction_verification_interface(
        axum::extract::State(service.clone()),
        axum::extract::State(service.account_service.clone()),
        axum::extract::State(crate::routes::Config {
            use_local_currency_exchange: true,
        }),
        axum::extract::State(service.exchange_rate_service.clone()),
        axum::extract::Query(
            serde_json::from_value(serde_json::json!({
                "web_auth_token": pending.web_auth_token,
            }))
            .unwrap(),
        ),
    )
    .await;
    use axum::response::IntoResponse;
    match page {
        Ok(_) => panic!("altered input value was rendered for confirmation"),
        Err(error) => assert_eq!(
            error.into_response().status(),
            axum::http::StatusCode::INTERNAL_SERVER_ERROR
        ),
    }
    let result = service
        .verify_with_confirmation_token(&pending.common_fields.id, &pending.confirmation_token)
        .await;
    assert!(matches!(
        result,
        Err(crate::error::TransactionVerificationError::BdkUtils(
            bdk_utils::error::BdkUtilError::InvalidPsbtAppSignature
        ))
    ));
    assert!(matches!(
        service.repo.fetch(&pending.common_fields.id).await.unwrap(),
        TransactionVerification::Pending(_)
    ));
    assert_eq!(grants.calls.load(Ordering::SeqCst), 0);
}

#[rstest]
fn signatures_must_cover_the_transaction_and_belong_to_the_app(
    #[values(false, true)] private: bool,
) {
    let fixture = signed_fixture(private);
    let wallet = fixture.provider().into_wallet().unwrap();
    assert_eq!(
        wallet.wallet_debit(&fixture.psbt).unwrap().total_amount,
        1_000_000
    );
    let mut mutations = Vec::new();
    let mut output = fixture.psbt.clone();
    output.unsigned_tx.output[0].value = Amount::from_sat(999);
    mutations.push(output);
    let mut unsigned = fixture.psbt.clone();
    unsigned.inputs[0].partial_sigs.clear();
    mutations.push(unsigned);
    let mut non_all = fixture.psbt.clone();
    non_all.inputs[0]
        .partial_sigs
        .values_mut()
        .next()
        .unwrap()
        .sighash_type = EcdsaSighashType::None;
    mutations.push(non_all);
    let mut metadata = fixture.psbt.clone();
    metadata.inputs[0].sighash_type = Some(EcdsaSighashType::None.into());
    mutations.push(metadata);
    let mut foreign_key = fixture.psbt.clone();
    let signature = *foreign_key.inputs[0].partial_sigs.values().next().unwrap();
    foreign_key.inputs[0].partial_sigs.clear();
    foreign_key.inputs[0].partial_sigs.insert(
        PublicKey::new(
            SecretKey::from_slice(&[8; 32])
                .unwrap()
                .public_key(&Secp256k1::new()),
        ),
        signature,
    );
    mutations.push(foreign_key);
    let mut hardware_signed = fixture.psbt.clone();
    let secp = Secp256k1::new();
    let (message, _) = hardware_signed
        .sighash_ecdsa(0, &mut SighashCache::new(&hardware_signed.unsigned_tx))
        .unwrap();
    hardware_signed.inputs[0].partial_sigs.clear();
    hardware_signed.inputs[0].partial_sigs.insert(
        PublicKey::new(fixture.hardware_secret.public_key(&secp)),
        ecdsa::Signature::sighash_all(secp.sign_ecdsa(&message, &fixture.hardware_secret)),
    );
    mutations.push(hardware_signed);
    for psbt in mutations {
        assert!(wallet.wallet_debit(&psbt).is_err());
    }
}

#[rstest]
fn every_input_value_must_be_authenticated(#[values(false, true)] private: bool) {
    let mut fixture = signed_fixture(private);
    fixture
        .psbt
        .unsigned_tx
        .input
        .push(fixture.psbt.unsigned_tx.input[0].clone());
    fixture.psbt.unsigned_tx.input[1].previous_output.vout = 1;
    fixture.psbt.inputs.push(fixture.psbt.inputs[0].clone());
    fixture.sign();
    let wallet = fixture.provider().into_wallet().unwrap();
    assert_eq!(
        wallet.wallet_debit(&fixture.psbt).unwrap().total_amount,
        2_000_000
    );
    fixture.psbt.inputs[1].witness_utxo.as_mut().unwrap().value = Amount::from_sat(1_100);
    assert!(wallet.wallet_debit(&fixture.psbt).is_err());
}

#[rstest]
#[tokio::test]
async fn mobile_pay_rejects_altered_amounts_before_persistence(
    #[values(false, true)] private: bool,
    #[values(false, true)] prompt: bool,
) {
    let (service, grants) = service_with_grant_counter().await;
    let fixture = signed_fixture(private);
    let account = account_for_fixture(&service, &fixture, Some(threshold())).await;
    let mut altered = fixture.psbt.clone();
    altered.inputs[0].witness_utxo.as_mut().unwrap().value = Amount::from_sat(1_100);
    let result = service
        .mobile_pay_initiate(
            &account.id,
            altered.clone(),
            bdk_utils::bdk::bitcoin::Network::Signet,
            CurrencyCode::USD,
            Satoshi,
            prompt,
            None,
            false,
        )
        .await;
    assert!(matches!(
        result,
        Err(crate::error::TransactionVerificationError::BdkUtils(
            bdk_utils::error::BdkUtilError::InvalidPsbtAppSignature
        ))
    ));
    assert!(service
        .repo
        .fetch_pending_by_txid(&altered.unsigned_tx.compute_txid())
        .await
        .unwrap()
        .is_none());
    assert_eq!(grants.calls.load(Ordering::SeqCst), 0);
}

#[rstest]
#[tokio::test]
async fn pending_request_requires_the_active_keyset(
    #[values(false, true)] private: bool,
    #[values(false, true)] inactive: bool,
) {
    let (service, grants) = service_with_grant_counter().await;
    let fixture = signed_fixture(private);
    let account = account_for_fixture(
        &service,
        &fixture,
        Some(TransactionVerificationPolicy::Always),
    )
    .await;
    let request = TransactionVerification::new_pending(
        &account.id,
        fixture.psbt,
        CurrencyCode::USD,
        Satoshi,
        false,
    );
    let TransactionVerification::Pending(pending) = &request else {
        unreachable!()
    };
    service.repo.persist(&request).await.unwrap();
    if inactive {
        let replacement = setup_account_with_transaction_verification_policy(None).await;
        let keyset_id = KeysetId::gen().unwrap();
        service
            .account_service
            .create_inactive_spending_keyset(account::service::CreateInactiveSpendingKeysetInput {
                account_id: account.id.clone(),
                spending_keyset_id: keyset_id.clone(),
                spending: replacement.active_spending_keyset().unwrap().clone(),
            })
            .await
            .unwrap();
        service
            .account_service
            .rotate_to_spending_keyset(account::service::RotateToSpendingKeysetInput {
                account_id: &account.id,
                keyset_id: &keyset_id,
            })
            .await
            .unwrap();
        let page = crate::routes::get_transaction_verification_interface(
            axum::extract::State(service.clone()),
            axum::extract::State(service.account_service.clone()),
            axum::extract::State(crate::routes::Config {
                use_local_currency_exchange: true,
            }),
            axum::extract::State(service.exchange_rate_service.clone()),
            axum::extract::Query(
                serde_json::from_value(serde_json::json!({
                    "web_auth_token": pending.web_auth_token,
                }))
                .unwrap(),
            ),
        )
        .await;
        assert!(page.is_err());
        let result = service
            .mobile_pay_initiate(
                &account.id,
                pending.common_fields.psbt.clone(),
                bdk_utils::bdk::bitcoin::Network::Signet,
                CurrencyCode::USD,
                Satoshi,
                true,
                None,
                false,
            )
            .await;
        assert!(result.is_err());
    }
    let result = service
        .verify_with_confirmation_token(&pending.common_fields.id, &pending.confirmation_token)
        .await;
    if inactive {
        assert!(matches!(
            result,
            Err(crate::error::TransactionVerificationError::BdkUtils(_))
        ));
        assert_eq!(grants.calls.load(Ordering::SeqCst), 0);
    } else {
        assert!(matches!(
            result.unwrap(),
            TransactionVerification::Success(_)
        ));
        assert_eq!(grants.calls.load(Ordering::SeqCst), 1);
    }
}

#[rstest]
#[tokio::test]
async fn active_keyset_validation_preserves_amount_errors(#[values(false, true)] private: bool) {
    let (service, _) = service_with_grant_counter().await;
    let mut fixture = signed_fixture(private);
    let account = account_for_fixture(&service, &fixture, None).await;
    fixture.psbt.unsigned_tx.output[0].value = Amount::from_sat(2_000_000);
    assert!(matches!(
        TransactionVerificationWallet::verified_for_account(&account, &fixture.psbt),
        Err(bdk_utils::error::BdkUtilError::PsbtOutputsExceedInputs)
    ));
}
