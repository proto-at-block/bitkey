//! Whether the wallet authorized the original, and the requests the verifier refuses.

mod common;

use bitcoin::bip32::{Xpriv, Xpub};
use bitcoin::hashes::Hash;
use bitcoin::sighash::EcdsaSighashType;
use bitcoin::{Amount, Network, ScriptBuf, TxOut, Witness};
use common::*;
use fee_bump_authorization::{
    verify_fee_bump, FeeBumpRequest, FeeBumpVerdict, FeeBumpVerificationError, UnauthorizedReason,
};

#[test]
fn approves_an_original_signed_by_the_wallet() {
    assert_approved(fixture().verify());
}

#[test]
fn approves_a_spend_at_a_deep_derivation_index() {
    assert_approved(fixture_for(Wallet::new(1), 10_000).verify());
}

#[test]
fn approves_an_original_with_more_inputs_than_most_wallets_spend() {
    let spent = (0..600)
        .map(|index| Spent { chain: RECEIVE, index, amount: Amount::from_sat(1_000) })
        .collect();
    assert_approved(fixture_spending(Wallet::new(1), spent).verify());
}

#[test]
fn approves_any_two_of_the_three_keys() {
    for pair in [[0, 1], [0, 2], [1, 2]] {
        let mut fixture = fixture();
        fixture.wallet.sign(&mut fixture.tx, &fixture.spent, &pair, EcdsaSighashType::All);
        assert_approved(fixture.verify());
    }
}

#[test]
fn rejects_signatures_from_keys_outside_the_wallet() {
    let mut fixture = fixture();
    let foreign: Vec<Vec<u8>> = fixture_for(Wallet::new(9), 3).tx.input[0].witness.to_vec();
    let mut elements: Vec<Vec<u8>> = fixture.tx.input[0].witness.to_vec();
    // Signatures from keys outside the wallet, in a correctly shaped witness.
    elements[1..=2].clone_from_slice(&foreign[1..=2]);
    fixture.tx.input[0].witness = Witness::from_slice(&elements);
    assert_unauthorized(fixture.verify(), UnauthorizedReason::InvalidSignature);
}

#[test]
fn rejects_a_garbage_witness() {
    let mut fixture = fixture();
    fixture.tx.input[0].witness = Witness::from_slice(&[vec![0x01], vec![0x02]]);
    assert_unauthorized(fixture.verify(), UnauthorizedReason::UnexpectedWitnessShape);
}

#[test]
fn rejects_the_same_txid_with_a_witness_signed_for_another_transaction() {
    let mut fixture = fixture();
    let original_txid = fixture.tx.compute_txid();
    let mut other = fixture.tx.clone();
    other.output[0].value = Amount::from_sat(69_000);
    fixture.wallet.sign(&mut other, &fixture.spent, &[0, 1], EcdsaSighashType::All);
    fixture.tx.input[0].witness = other.input[0].witness.clone();

    assert_eq!(fixture.tx.compute_txid(), original_txid);
    assert_unauthorized(fixture.verify(), UnauthorizedReason::InvalidSignature);
}

#[test]
fn rejects_every_sighash_type_other_than_all() {
    for sighash in [
        EcdsaSighashType::AllPlusAnyoneCanPay,
        EcdsaSighashType::None,
        EcdsaSighashType::NonePlusAnyoneCanPay,
        EcdsaSighashType::Single,
        EcdsaSighashType::SinglePlusAnyoneCanPay,
    ] {
        let mut fixture = fixture();
        fixture.sign(sighash);
        assert_unauthorized(fixture.verify(), UnauthorizedReason::NonDefaultSighash);
    }
}

#[test]
fn rejects_signatures_in_the_wrong_order() {
    let mut fixture = fixture();
    let mut elements: Vec<Vec<u8>> = fixture.tx.input[0].witness.to_vec();
    elements.swap(1, 2);
    fixture.tx.input[0].witness = Witness::from_slice(&elements);
    assert_unauthorized(fixture.verify(), UnauthorizedReason::InvalidSignature);
}

#[test]
fn rejects_unexpected_witness_elements() {
    let signed = fixture();
    let valid: Vec<Vec<u8>> = signed.tx.input[0].witness.to_vec();
    let witness_script = valid[3].clone();
    let other_script = signed.wallet.definite(RECEIVE, 4).explicit_script().unwrap().to_bytes();
    let cases: Vec<Vec<Vec<u8>>> = vec![
        // Non-empty dummy
        vec![vec![0x01], valid[1].clone(), valid[2].clone(), witness_script.clone()],
        // Extra leading element
        vec![vec![], vec![], valid[1].clone(), valid[2].clone(), witness_script.clone()],
        // One signature
        vec![vec![], valid[1].clone(), witness_script.clone()],
        // Different witness script
        vec![vec![], valid[1].clone(), valid[2].clone(), other_script],
        vec![],
    ];
    for elements in cases {
        let mut fixture = fixture();
        fixture.tx.input[0].witness = Witness::from_slice(&elements);
        assert_unauthorized(fixture.verify(), UnauthorizedReason::UnexpectedWitnessShape);
    }
}

#[test]
fn rejects_a_script_sig() {
    let mut fixture = fixture();
    fixture.tx.input[0].script_sig = ScriptBuf::from_bytes(vec![0x51]);
    assert_unauthorized(fixture.verify(), UnauthorizedReason::NonEmptyScriptSig);
}

#[test]
fn rejects_bytes_that_hash_to_a_different_txid() {
    let mut request = fixture().request();
    request.original_txid = bitcoin::Txid::from_byte_array([0x33; 32]).to_string();
    assert_unauthorized(verify_fee_bump(request).unwrap(), UnauthorizedReason::TxidMismatch);
}

#[test]
fn rejects_malformed_original_bytes() {
    let mut request = fixture().request();
    request.original_tx.push(0x00);
    assert_unauthorized(
        verify_fee_bump(request).unwrap(),
        UnauthorizedReason::MalformedTransaction,
    );
}

#[test]
fn rejects_spending_the_same_output_twice() {
    let mut fixture = fixture();
    fixture.tx.input[1].previous_output = fixture.tx.input[0].previous_output;
    fixture.spent[1] = fixture.spent[0].clone();
    fixture.sign(EcdsaSighashType::All);
    assert_unauthorized(fixture.verify(), UnauthorizedReason::DuplicateInput);
}

#[test]
fn rejects_an_output_index_the_parent_does_not_have() {
    let mut fixture = fixture();
    fixture.tx.input[1].previous_output.vout = 2;
    assert_unauthorized(fixture.verify(), UnauthorizedReason::InvalidOutpoint);
}

#[test]
fn does_not_accept_a_parent_with_an_inflated_amount() {
    let mut fixture = fixture();
    fixture.parents[0].output[0].value = Amount::from_sat(1_060_000);
    fixture.spent[0].amount = fixture.parents[0].output[0].value;
    fixture.sign(EcdsaSighashType::All);
    // The altered parent hashes to a different txid, so the real parent is still missing.
    assert!(matches!(fixture.verify(), FeeBumpVerdict::MissingData { .. }));
}

#[test]
fn reports_missing_and_undecodable_parents() {
    for parent_txs in [vec![], vec![vec![0x01, 0x02]]] {
        let mut request = fixture().request();
        request.parent_txs = parent_txs;
        assert!(matches!(verify_fee_bump(request).unwrap(), FeeBumpVerdict::MissingData { .. }));
    }
}

#[test]
fn rejects_another_wallets_output() {
    // Validly signed by keys outside the wallet, with the PSBT giving the wallet's keys at the
    // same derivations.
    let mut fixture = fixture_for(Wallet::new(9), 3);
    fixture.wallet = Wallet::new(1);
    assert_unauthorized(fixture.verify(), UnauthorizedReason::NotWalletInput);
}

#[test]
fn accepts_descriptors_with_private_keys() {
    let mut request = fixture().request();
    let wallet = Wallet::new(1);
    let xpub = Xpub::from_priv(&wallet.secp, &wallet.xprvs[0]).to_string();
    request.descriptors = request
        .descriptors
        .iter()
        .map(|descriptor| descriptor.replacen(&xpub, &wallet.xprvs[0].to_string(), 1))
        .collect();
    assert_approved(verify_fee_bump(request).unwrap());
}

#[test]
fn enforces_resource_limits() {
    let exceeded = |request: FeeBumpRequest| {
        matches!(verify_fee_bump(request).unwrap(), FeeBumpVerdict::LimitExceeded { .. })
    };

    let mut request = fixture().request();
    request.original_tx = vec![0; 400_001];
    assert!(exceeded(request), "original over 400,000 bytes");

    // Under the byte limit, but every non-witness byte weighs four units.
    let mut heavy = fixture();
    heavy.tx.output.push(TxOut {
        value: Amount::ZERO,
        script_pubkey: ScriptBuf::from_bytes(vec![0x6a; 100_001]),
    });
    let request = heavy.request();
    assert!(request.original_tx.len() < 400_000);
    assert!(exceeded(request), "original over 400,000 weight units");

    let mut request = fixture().request();
    request.parent_txs = vec![request.parent_txs[0].clone(); 3];
    assert!(exceeded(request), "more parents than inputs");

    let mut request = fixture().request();
    request.parent_txs = vec![vec![0; 4_000_001]];
    assert!(exceeded(request), "parent over 4,000,000 bytes");
}

#[test]
fn rejects_unsupported_descriptors() {
    let wallet = Wallet::new(1);
    let xpub = Xpub::from_priv(&wallet.secp, &wallet.xprvs[0]);
    let mainnet = Xpriv::new_master(Network::Bitcoin, &[1; 16]).unwrap();
    let mainnet = Xpub::from_priv(&wallet.secp, &mainnet);
    let descriptors = [
        format!("wpkh({xpub}/0/*)"),
        wallet.descriptor(RECEIVE).replace("sortedmulti", "multi"),
        wallet.descriptor(RECEIVE).replacen("/0/*", "/0/*'", 1),
        wallet.descriptor(RECEIVE).replacen("/0/*", "/<0;1>/*", 1),
        wallet.descriptor(RECEIVE).replacen(&xpub.to_string(), &mainnet.to_string(), 1),
    ];
    for descriptor in descriptors {
        let mut request = fixture().request();
        request.descriptors = vec![descriptor.clone()];
        assert!(
            matches!(
                verify_fee_bump(request),
                Err(FeeBumpVerificationError::InvalidDescriptor { .. })
            ),
            "{descriptor}"
        );
    }
}

#[test]
fn rejects_invalid_requests() {
    let invalid_requests: [&dyn Fn(&mut FeeBumpRequest); 2] = [
        &|r| r.descriptors = vec![],
        &|r| r.original_txid = "not a txid".into(),
    ];
    for configure in invalid_requests {
        let mut request = fixture().request();
        configure(&mut request);
        assert!(matches!(
            verify_fee_bump(request),
            Err(FeeBumpVerificationError::InvalidRequest { .. })
        ));
    }
}
