//! A wallet with real 2-of-3 keys, an original it signed, and a replacement like BDK builds.

#![allow(dead_code)]

use std::collections::HashMap;
use std::str::FromStr;

use bitcoin::bip32::{Xpriv, Xpub};
use bitcoin::hashes::Hash;
use bitcoin::psbt::Psbt;
use bitcoin::secp256k1::{All, Secp256k1};
use bitcoin::sighash::EcdsaSighashType;
use bitcoin::transaction::Version;
use bitcoin::{
    absolute, consensus, Amount, Network, OutPoint, ScriptBuf, Sequence, Transaction, TxIn, TxOut,
    Witness,
};
use fee_bump_authorization::{verify_fee_bump, FeeBumpRequest, FeeBumpVerdict, UnauthorizedReason};
use miniscript::psbt::{PsbtInputExt, PsbtInputSatisfier};
use miniscript::{DefiniteDescriptorKey, Descriptor, DescriptorPublicKey};

pub const RECEIVE: u32 = 0;
pub const CHANGE: u32 = 1;

pub struct Wallet {
    pub secp: Secp256k1<All>,
    pub xprvs: Vec<Xpriv>,
}

impl Wallet {
    pub fn new(seed: u8) -> Self {
        let xprvs = (0..3)
            .map(|key| Xpriv::new_master(Network::Regtest, &[seed, key, 7, 7, 7, 7, 7, 7]).unwrap())
            .collect();
        Self { secp: Secp256k1::new(), xprvs }
    }

    pub fn descriptor(&self, chain: u32) -> String {
        let keys: Vec<String> = self
            .xprvs
            .iter()
            .map(|xprv| format!("{}/{chain}/*", Xpub::from_priv(&self.secp, xprv)))
            .collect();
        format!("wsh(sortedmulti(2,{}))", keys.join(","))
    }

    pub fn descriptors(&self) -> Vec<String> {
        vec![self.descriptor(RECEIVE), self.descriptor(CHANGE)]
    }

    pub fn definite(&self, chain: u32, index: u32) -> Descriptor<DefiniteDescriptorKey> {
        Descriptor::<DescriptorPublicKey>::from_str(&self.descriptor(chain))
            .unwrap()
            .at_derivation_index(index)
            .unwrap()
    }

    pub fn script_pubkey(&self, chain: u32, index: u32) -> ScriptBuf {
        self.definite(chain, index).script_pubkey()
    }

    /// Signs every input of `tx`, which spends `spent`, with the keys at `keys` positions in
    /// [`Wallet::xprvs`], and builds the witnesses from the PSBT signatures as BDK does.
    pub fn sign(
        &self,
        tx: &mut Transaction,
        spent: &[Spent],
        keys: &[usize],
        sighash: EcdsaSighashType,
    ) {
        let mut unsigned = tx.clone();
        for input in &mut unsigned.input {
            input.witness = Witness::new();
        }
        let mut psbt = Psbt::from_unsigned_tx(unsigned).unwrap();
        for (psbt_input, spent) in psbt.inputs.iter_mut().zip(spent) {
            psbt_input.witness_utxo = Some(TxOut {
                value: spent.amount,
                script_pubkey: self.script_pubkey(spent.chain, spent.index),
            });
            psbt_input.sighash_type = Some(sighash.into());
            psbt_input
                .update_with_descriptor_unchecked(&self.definite(spent.chain, spent.index))
                .unwrap();
        }
        for &key in keys {
            psbt.sign(&self.xprvs[key], &self.secp).unwrap();
        }
        for (index, (input, spent)) in tx.input.iter_mut().zip(spent).enumerate() {
            self.definite(spent.chain, spent.index)
                .satisfy(input, PsbtInputSatisfier::new(&psbt, index))
                .unwrap();
        }
    }
}

/// A wallet output the original spends.
#[derive(Clone)]
pub struct Spent {
    pub chain: u32,
    pub index: u32,
    pub amount: Amount,
}

pub struct Fixture {
    pub wallet: Wallet,
    /// Transactions whose outputs the original or the replacement spend.
    pub parents: Vec<Transaction>,
    pub spent: Vec<Spent>,
    pub tx: Transaction,
    pub replacement: Transaction,
    /// The (chain, index) the replacement's PSBT gives for each wallet input it spends.
    pub derivations: HashMap<OutPoint, (u32, u32)>,
}

pub const EXTERNAL: [u8; 22] = [
    0x00, 0x14, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22, 0x22,
    0x22, 0x22, 0x22, 0x22, 0x22, 0x22,
];

pub fn transaction(input: Vec<TxIn>, output: Vec<TxOut>) -> Transaction {
    Transaction {
        version: Version::TWO,
        lock_time: absolute::LockTime::ZERO,
        input,
        output,
    }
}

pub fn spend(outpoint: OutPoint) -> TxIn {
    TxIn {
        previous_output: outpoint,
        script_sig: ScriptBuf::new(),
        sequence: Sequence::ENABLE_RBF_NO_LOCKTIME,
        witness: Witness::new(),
    }
}

/// A parent paying two wallet outputs, and an original spending both, one from the receive
/// chain at index 3 and one from the change chain at index 5, to pay 70,000 sats to an external
/// script with 29,000 sats of change. The replacement pays 1,000 sats more fee out of the change.
pub fn fixture() -> Fixture {
    fixture_for(Wallet::new(1), 3)
}

/// The fixture signed by `wallet`, spending its receive output at `receive_index`.
pub fn fixture_for(wallet: Wallet, receive_index: u32) -> Fixture {
    let spent = vec![
        Spent { chain: RECEIVE, index: receive_index, amount: Amount::from_sat(60_000) },
        Spent { chain: CHANGE, index: 5, amount: Amount::from_sat(40_000) },
    ];
    fixture_spending(wallet, spent)
}

/// An original signed by `wallet` spending `spent`, all paid by one parent, to pay 70,000 sats
/// to an external script with the rest less 1,000 sats of fee as change. The replacement pays
/// 1,000 sats more fee out of the change.
pub fn fixture_spending(wallet: Wallet, spent: Vec<Spent>) -> Fixture {
    let total: Amount = spent.iter().map(|s| s.amount).sum();
    let change_amount = total - Amount::from_sat(71_000);
    let parent = transaction(
        vec![spend(OutPoint::new(bitcoin::Txid::from_byte_array([0x11; 32]), 0))],
        spent
            .iter()
            .map(|s| TxOut { value: s.amount, script_pubkey: wallet.script_pubkey(s.chain, s.index) })
            .collect(),
    );
    let inputs: Vec<TxIn> = (0..spent.len() as u32)
        .map(|vout| spend(OutPoint::new(parent.compute_txid(), vout)))
        .collect();
    let change = wallet.script_pubkey(CHANGE, 6);
    let tx = transaction(
        inputs.clone(),
        vec![payment(70_000), TxOut { value: change_amount, script_pubkey: change.clone() }],
    );
    let derivations = inputs
        .iter()
        .zip(&spent)
        .map(|(input, s)| (input.previous_output, (s.chain, s.index)))
        .collect();
    let replacement = transaction(
        inputs,
        vec![
            payment(70_000),
            TxOut { value: change_amount - Amount::from_sat(1_000), script_pubkey: change },
        ],
    );
    let mut fixture = Fixture { wallet, parents: vec![parent], spent, tx, replacement, derivations };
    fixture.sign(EcdsaSighashType::All);
    fixture
}

pub fn payment(sats: u64) -> TxOut {
    TxOut { value: Amount::from_sat(sats), script_pubkey: ScriptBuf::from_bytes(EXTERNAL.to_vec()) }
}

impl Fixture {
    /// Signs the original with the first two keys using `sighash`.
    pub fn sign(&mut self, sighash: EcdsaSighashType) {
        self.wallet.sign(&mut self.tx, &self.spent, &[0, 1], sighash);
    }

    /// The replacement as a PSBT whose inputs describe the outputs they spend and, as BDK fills
    /// them in, where the wallet derives them.
    pub fn replacement_psbt(&self) -> Psbt {
        let mut psbt = Psbt::from_unsigned_tx(self.replacement.clone()).unwrap();
        for (input, psbt_input) in self.replacement.input.iter().zip(&mut psbt.inputs) {
            let outpoint = input.previous_output;
            psbt_input.witness_utxo = self
                .parents
                .iter()
                .find(|parent| parent.compute_txid() == outpoint.txid)
                .map(|parent| parent.output[outpoint.vout as usize].clone());
            if let Some(&(chain, index)) = self.derivations.get(&outpoint) {
                psbt_input
                    .update_with_descriptor_unchecked(&self.wallet.definite(chain, index))
                    .unwrap();
            }
        }
        psbt
    }

    pub fn request(&self) -> FeeBumpRequest {
        FeeBumpRequest {
            original_txid: self.tx.compute_txid().to_string(),
            original_tx: consensus::serialize(&self.tx),
            parent_txs: self.parents.iter().map(consensus::serialize).collect(),
            descriptors: self.wallet.descriptors(),
            network: Network::Regtest,
            replacement: self.replacement_psbt(),
        }
    }

    pub fn verify(&self) -> FeeBumpVerdict {
        verify_fee_bump(self.request()).unwrap()
    }
}

pub fn assert_unauthorized(verdict: FeeBumpVerdict, expected: UnauthorizedReason) {
    match verdict {
        FeeBumpVerdict::OriginalUnauthorized { reason, .. } if reason == expected => {}
        other => panic!("expected OriginalUnauthorized({expected:?}), got {other:?}"),
    }
}

pub fn assert_approved(verdict: FeeBumpVerdict) {
    assert_eq!(verdict, FeeBumpVerdict::Approved);
}
