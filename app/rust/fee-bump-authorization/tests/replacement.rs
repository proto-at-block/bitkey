//! Whether the replacement replaces the verified original, and how its PSBT locates the wallet's
//! inputs.

mod common;

use bitcoin::hashes::Hash;
use bitcoin::{Amount, OutPoint, TxOut, Txid};
use common::*;
use fee_bump_authorization::{verify_fee_bump, FeeBumpVerdict, UnauthorizedReason};

#[test]
fn rejects_dropping_an_original_input() {
    let mut fixture = fixture();
    fixture.replacement.input.pop();
    assert!(matches!(fixture.verify(), FeeBumpVerdict::ReplacementRejected { .. }));
}

#[test]
fn approves_adding_a_wallet_input() {
    let mut fixture = fixture();
    let parent = transaction(
        vec![spend(OutPoint::new(Txid::from_byte_array([0x44; 32]), 0))],
        vec![TxOut { value: Amount::from_sat(10_000), script_pubkey: fixture.wallet.script_pubkey(RECEIVE, 7) }],
    );
    let outpoint = OutPoint::new(parent.compute_txid(), 0);
    fixture.replacement.input.push(spend(outpoint));
    fixture.replacement.output[1].value = Amount::from_sat(38_000);
    fixture.derivations.insert(outpoint, (RECEIVE, 7));
    assert_approved(fixture.verify());
}

#[test]
fn rejects_an_input_without_a_derivation() {
    let mut request = fixture().request();
    request.replacement.inputs[0].bip32_derivation.clear();
    assert_unauthorized(verify_fee_bump(request).unwrap(), UnauthorizedReason::NotWalletInput);
}

#[test]
fn rejects_an_input_with_a_wrong_derivation() {
    let mut fixture = fixture();
    let outpoint = fixture.tx.input[0].previous_output;
    fixture.derivations.insert(outpoint, (RECEIVE, 4));
    assert_unauthorized(fixture.verify(), UnauthorizedReason::NotWalletInput);
}
