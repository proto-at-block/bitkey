use std::collections::{BTreeMap, HashSet};
use std::str::FromStr;
use std::{env, fmt};

pub use bdk_electrum as electrum;
pub use bdk_wallet as bdk;
use bdk_wallet::bitcoin::psbt::raw::ProprietaryKey;
use bdk_wallet::chain::keychain_txout::DEFAULT_LOOKAHEAD;

use bdk_wallet::bitcoin::bip32::{ChildNumber, KeySource};
use bdk_wallet::bitcoin::psbt::Psbt;
use bdk_wallet::bitcoin::secp256k1::{PublicKey as SecpPublicKey, Scalar, Secp256k1};

use bdk_bitcoind_rpc::bitcoincore_rpc::{Auth, Client, RpcApi};
use bdk_electrum::electrum_client::Client as ElectrumClient;
use bdk_electrum::electrum_client::Config as ElectrumConfig;
use bdk_electrum::electrum_client::Error as ElectrumClientError;
use bdk_electrum::{electrum_client, BdkElectrumClient};
use bdk_wallet::bitcoin::{Address, Amount, BlockHash, ScriptBuf, TxOut, Txid};
use bdk_wallet::descriptor::ExtendedDescriptor;
use bdk_wallet::miniscript::descriptor::DescriptorXKey;
use bdk_wallet::miniscript::{Descriptor, DescriptorPublicKey};
use bdk_wallet::KeychainKind;
use bdk_wallet::{bitcoin::Network, Wallet};
pub use crypto::chaincode_delegation::common::{PROPRIETARY_KEY_PREFIX, PROPRIETARY_KEY_SUBTYPE};
use feature_flags::flag::{evaluate_flag_value, ContextKey};
use tracing::{event, instrument, Level};
use url::Url;

use error::BdkUtilError;
use errors::ApiError;
use feature_flags::service::Service as FeatureFlagsService;
use flags::{
    FLAG_MAINNET_ELECTRUM_RPC_URI, FLAG_SIGNET_ELECTRUM_RPC_URI, FLAG_TESTNET_ELECTRUM_RPC_URI,
};

pub mod constants;
pub mod error;
pub mod flags;
pub mod metrics;
pub mod serde;
pub mod signature;

pub trait TransactionBroadcasterTrait: Send + Sync {
    fn broadcast(
        &self,
        network: Network,
        transaction: &mut Psbt,
        rpc_uris: &ElectrumRpcUris,
    ) -> Result<(), BdkUtilError>;
}

impl fmt::Debug for dyn TransactionBroadcasterTrait {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "Trait object of TransactionBroadcasterTrait")
    }
}

// Messages from bitcoind, passed through by the Electrum server inside a Protocol error.
// Each one is matched on its own text, not on the RPC code: for example -26 also carries
// "min relay fee not met", which has its own mapping. The one exception is -27 (below).
// The same transaction is already confirmed. Bitcoin Core v28.0 and later send
// "Transaction outputs already in utxo set"; v25.0 to v27.x send "Transaction already in
// block chain". Both are matched because the version behind an Electrum server is not known.
const ALREADY_IN_UTXO_SET_MESSAGE: &str = "Transaction outputs already in utxo set";
const ALREADY_IN_BLOCK_CHAIN_MESSAGE: &str = "Transaction already in block chain";
// bitcoind's RPC code for the two messages above (RPC_VERIFY_ALREADY_IN_UTXO_SET). Unlike -25 and
// -26, bitcoind uses it for nothing else, so it is safe to match on its own. Electrum servers that
// pass bitcoind's error through as JSON include it; servers that only pass the text don't.
const ALREADY_IN_UTXO_SET_RPC_CODE: i64 = -27;
const BAD_TXNS_MISSING_OR_SPENT_MESSAGE: &str = "bad-txns-inputs-missingorspent";
const MIN_RELAY_FEE_NOT_MET_MESSAGE: &str = "min relay fee not met";
// Another mempool transaction spends the same input and RBF does not allow the replacement.
const MEMPOOL_CONFLICT_MESSAGE: &str = "txn-mempool-conflict";
// Replacement of a mempool transaction (RBF) rejected for a too low fee.
const RBF_INSUFFICIENT_FEE_MESSAGE: &str = "insufficient fee, rejecting replacement";

pub struct TransactionBroadcaster;

impl TransactionBroadcasterTrait for TransactionBroadcaster {
    #[instrument(skip(self, transaction))]
    fn broadcast(
        &self,
        network: Network,
        transaction: &mut Psbt,
        rpc_uris: &ElectrumRpcUris,
    ) -> Result<(), BdkUtilError> {
        let client = get_bdk_electrum_client(network, rpc_uris)?;
        broadcast_with(transaction, |tx| client.transaction_broadcast(tx))?;

        Ok(())
    }
}

fn broadcast_with(
    transaction: &mut Psbt,
    broadcast: impl FnOnce(
        &bdk_wallet::bitcoin::Transaction,
    ) -> Result<bdk_wallet::bitcoin::Txid, electrum_client::Error>,
) -> Result<(), BdkUtilError> {
    match broadcast(&transaction.to_owned().extract_tx()?) {
        Ok(_) => Ok(()),
        Err(error) => match already_confirmed_message(&error) {
            // The transaction is already confirmed. We broadcast on both App and Server, so
            // this happens when the other side "wins" the race, or on a retry. The money
            // moved, so this is a success.
            Some(message) => {
                event!(
                    Level::INFO,
                    "PSBT already confirmed, treating broadcast as success: {}",
                    message
                );
                Ok(())
            }
            None => Err(as_bdk_util_err(error)),
        },
    }
}

/// Returns a description of why `error` means the transaction is already confirmed, if it does:
/// the known text it carries, or bitcoind's already-confirmed RPC code when neither known text
/// matches. The code-only case logs a warning so a new wording gets noticed.
fn already_confirmed_message(error: &electrum_client::Error) -> Option<&'static str> {
    let message = [ALREADY_IN_UTXO_SET_MESSAGE, ALREADY_IN_BLOCK_CHAIN_MESSAGE]
        .into_iter()
        .find(|message| protocol_message_contains(error, message));
    if message.is_none() && bitcoind_rpc_code(error) == Some(ALREADY_IN_UTXO_SET_RPC_CODE) {
        event!(
            Level::WARN,
            "Broadcast error has bitcoind RPC code {} but no known already-confirmed text: {}",
            ALREADY_IN_UTXO_SET_RPC_CODE,
            error
        );
        return Some("bitcoind's already-confirmed RPC code");
    }
    message
}

/// Returns the bitcoind RPC error code inside an Electrum Protocol error, when the Electrum server
/// passes bitcoind's error through as JSON, for example
/// `sendrawtransaction RPC error: {"code":-27,"message":"..."}`.
fn bitcoind_rpc_code(error: &electrum_client::Error) -> Option<i64> {
    let ElectrumClientError::Protocol(json_value) = error else {
        return None;
    };
    let message = json_value.get("message")?.as_str()?;
    let bitcoind_error = &message[message.find('{')?..];
    serde_json::Deserializer::from_str(bitcoind_error)
        .into_iter::<serde_json::Value>()
        .next()?
        .ok()?
        .get("code")?
        .as_i64()
}

fn protocol_message_contains(error: &electrum_client::Error, needle: &str) -> bool {
    match error {
        ElectrumClientError::Protocol(json_value) => json_value.to_string().contains(needle),
        _ => false,
    }
}

fn as_bdk_util_err(value: electrum_client::Error) -> BdkUtilError {
    if protocol_message_contains(&value, BAD_TXNS_MISSING_OR_SPENT_MESSAGE) {
        event!(
            Level::WARN,
            "Failed to broadcast PSBT with message: {}",
            BAD_TXNS_MISSING_OR_SPENT_MESSAGE
        );
        return BdkUtilError::TransactionInputAlreadySpentError;
    }

    if protocol_message_contains(&value, MIN_RELAY_FEE_NOT_MET_MESSAGE) {
        event!(
            Level::ERROR,
            "Failed to broadcast PSBT with message: {}",
            MIN_RELAY_FEE_NOT_MET_MESSAGE
        );
        return BdkUtilError::MinRelayFeeNotMetError;
    }

    for message in [MEMPOOL_CONFLICT_MESSAGE, RBF_INSUFFICIENT_FEE_MESSAGE] {
        if protocol_message_contains(&value, message) {
            event!(
                Level::WARN,
                "Failed to broadcast PSBT with message: {}",
                message
            );
            return BdkUtilError::TransactionConflictError;
        }
    }

    event!(
        Level::ERROR,
        "Failed to broadcast PSBT: {}",
        value.to_string()
    );

    BdkUtilError::TransactionBroadcastError(value)
}

pub fn get_electrum_client(
    network: Network,
    rpc_uris: &ElectrumRpcUris,
) -> Result<ElectrumClient, BdkUtilError> {
    let electrum_config = get_electrum_server(network, rpc_uris)?;
    let config = ElectrumConfig::builder().timeout(Some(5)).build();
    Ok(ElectrumClient::from_config(
        &electrum_config.to_url(),
        config,
    )?)
}

pub fn get_bdk_electrum_client(
    network: Network,
    rpc_uris: &ElectrumRpcUris,
) -> Result<BdkElectrumClient<ElectrumClient>, BdkUtilError> {
    Ok(BdkElectrumClient::new(get_electrum_client(
        network, rpc_uris,
    )?))
}

#[derive(Clone)]
pub struct ElectrumServerConfig {
    pub scheme: String,
    pub host: String,
    pub port: u16,
}

impl ElectrumServerConfig {
    fn to_url(&self) -> String {
        format!("{}://{}:{}", self.scheme, self.host, self.port)
    }
}

#[derive(Debug, Clone)]
pub struct ElectrumRpcUris {
    pub mainnet: String,
    pub testnet: String,
    pub signet: String,
}

pub fn generate_electrum_rpc_uris(
    service: &FeatureFlagsService,
    context_key: Option<ContextKey>,
) -> ElectrumRpcUris {
    let (mainnet, testnet, signet) = context_key
        .as_ref()
        .map(|context_key| {
            // The following `evaluate_flag_value` calls should not fail, but just to be safe, we fall
            // back to the default flag value.
            macro_rules! evaluate_flag_with_fallback {
                ($flag: expr, $network: expr) => {
                    evaluate_flag_value(service, $flag.key, context_key).unwrap_or_else(|e| {
                        event!(
                            Level::WARN,
                            "Failed to resolve {} Electrum RPC URI using app installation ID: {e}",
                            $network,
                        );
                        $flag.resolver(service).resolve()
                    })
                };
            }
            let mainnet = evaluate_flag_with_fallback!(FLAG_MAINNET_ELECTRUM_RPC_URI, "mainnet");
            let testnet = evaluate_flag_with_fallback!(FLAG_TESTNET_ELECTRUM_RPC_URI, "testnet");
            let signet = evaluate_flag_with_fallback!(FLAG_SIGNET_ELECTRUM_RPC_URI, "signet");
            (mainnet, testnet, signet)
        })
        .unwrap_or_else(|| {
            let mainnet = FLAG_MAINNET_ELECTRUM_RPC_URI.resolver(service).resolve();
            let testnet = FLAG_TESTNET_ELECTRUM_RPC_URI.resolver(service).resolve();
            let signet = FLAG_SIGNET_ELECTRUM_RPC_URI.resolver(service).resolve();
            (mainnet, testnet, signet)
        });

    ElectrumRpcUris {
        mainnet,
        testnet,
        signet,
    }
}

pub fn get_electrum_server(
    network: Network,
    rpc_uris: &ElectrumRpcUris,
) -> Result<ElectrumServerConfig, BdkUtilError> {
    match network {
        Network::Bitcoin => parse_electrum_server(&rpc_uris.mainnet),
        Network::Testnet => parse_electrum_server(&rpc_uris.testnet),
        Network::Signet => parse_electrum_server(&rpc_uris.signet),
        Network::Regtest => {
            let server = env::var("REGTEST_ELECTRUM_SERVER_URI")
                .map_err(|_| BdkUtilError::UnsupportedBitcoinNetwork(network.to_string()))?;
            parse_electrum_server(&server)
        }
        _ => Err(BdkUtilError::UnsupportedBitcoinNetwork(network.to_string())),
    }
}

pub fn parse_electrum_server(server: &str) -> Result<ElectrumServerConfig, BdkUtilError> {
    let url = Url::parse(server).map_err(|_| BdkUtilError::MalformedURI)?;
    let host = url.host().ok_or(BdkUtilError::MalformedURI)?.to_string();
    let port = url.port().ok_or(BdkUtilError::MalformedURI)?;

    Ok(ElectrumServerConfig {
        scheme: url.scheme().to_string(),
        host,
        port,
    })
}

pub const FULL_SCAN_STOP_GAP_AND_BATCH_SIZE: (usize, usize) = (20, 200);

#[instrument(name = "sync_wallet", fields(network), skip(wallet))]
pub fn sync_wallet(wallet: &mut Wallet, rpc_uris: &ElectrumRpcUris) -> Result<(), BdkUtilError> {
    let (stop_gap, batch_size) = FULL_SCAN_STOP_GAP_AND_BATCH_SIZE;

    let network = wallet.network();
    let client = get_bdk_electrum_client(network, rpc_uris)?;
    let request = wallet.start_full_scan();

    let update = client.full_scan(request, stop_gap, batch_size, true)?;

    wallet.apply_update(update)?;
    Ok(())
}

pub fn validate_xpubs(xpubs: &[String]) -> Result<(), ApiError> {
    if xpubs
        .iter()
        .map(|xpub_str| DescriptorPublicKey::from_str(xpub_str))
        .all(|r| r.is_ok())
    {
        Ok(())
    } else {
        Err(ApiError::GenericBadRequest(
            "Invalid input: One or both of the XPubs is invalid".to_string(),
        ))
    }
}

const RECEIVING_PATH: [ChildNumber; 1] = [ChildNumber::Normal { index: 0 }];
const CHANGE_PATH: [ChildNumber; 1] = [ChildNumber::Normal { index: 1 }];

#[derive(Clone, Debug)]
pub struct DescriptorKeyset {
    network: Network,
    app: DescriptorPublicKey,
    hw: DescriptorPublicKey,
    server: DescriptorPublicKey,
}

impl DescriptorKeyset {
    pub fn app_dpub(&self) -> &DescriptorPublicKey {
        &self.app
    }

    pub fn new(
        network: Network,
        app: DescriptorPublicKey,
        hw: DescriptorPublicKey,
        server: DescriptorPublicKey,
    ) -> Self {
        Self {
            network,
            app,
            hw,
            server,
        }
    }

    pub fn receiving(&self) -> DescriptorKeyset {
        self.derive(&RECEIVING_PATH)
    }
    pub fn change(&self) -> DescriptorKeyset {
        self.derive(&CHANGE_PATH)
    }

    fn derive(&self, path: &[ChildNumber]) -> DescriptorKeyset {
        DescriptorKeyset {
            network: self.network,
            app: extend_descriptor_public_key(&self.app, path),
            hw: extend_descriptor_public_key(&self.hw, path),
            server: extend_descriptor_public_key(&self.server, path),
        }
    }

    pub fn into_multisig_descriptor(self) -> Result<ExtendedDescriptor, BdkUtilError> {
        Descriptor::<DescriptorPublicKey>::new_wsh_sortedmulti(
            2,
            vec![self.app, self.hw, self.server],
        )
        .map_err(BdkUtilError::GenerateDescriptorForDescriptorKeyset)
    }

    pub fn generate_wallet(
        &self,
        sync: bool,
        rpc_uris: &ElectrumRpcUris,
    ) -> Result<Wallet, BdkUtilError> {
        self.generate_wallet_with_lookahead(sync, rpc_uris, None)
    }

    pub fn generate_wallet_with_lookahead(
        &self,
        sync: bool,
        rpc_uris: &ElectrumRpcUris,
        lookahead: Option<u32>,
    ) -> Result<Wallet, BdkUtilError> {
        let mut wallet =
            self.unsynced_wallet_with_lookahead(lookahead.unwrap_or(DEFAULT_LOOKAHEAD))?;
        if sync {
            sync_wallet(&mut wallet, rpc_uris)?;
        }
        Ok(wallet)
    }

    pub fn generate_unsynced_wallet(&self) -> Result<Wallet, BdkUtilError> {
        self.unsynced_wallet_with_lookahead(DEFAULT_LOOKAHEAD)
    }

    fn unsynced_wallet_with_lookahead(&self, lookahead: u32) -> Result<Wallet, BdkUtilError> {
        Ok(Wallet::create(
            self.receiving().into_multisig_descriptor()?,
            self.change().into_multisig_descriptor()?,
        )
        .network(self.network)
        .lookahead(lookahead)
        .create_wallet_no_persist()?)
    }
}

pub const CHECK_SCRIPT_NUM_CACHED_ADDRESSES: u32 = 1000;

pub fn is_addressed_to_wallet(
    synced_wallet: &Wallet,
    script: &ScriptBuf,
) -> Result<bool, BdkUtilError> {
    Ok(script_belongs_to_wallet(synced_wallet, script))
}

pub fn is_psbt_addressed_to_wallet(
    synced_wallet: &Wallet,
    psbt: &Psbt,
) -> Result<bool, BdkUtilError> {
    Ok(psbt_outputs_within_address_cap(
        synced_wallet,
        psbt,
        CHECK_SCRIPT_NUM_CACHED_ADDRESSES,
    ))
}

/// Checks that every output pays one of the wallet's first `address_cap`
/// addresses on either keychain.
fn psbt_outputs_within_address_cap(wallet: &Wallet, psbt: &Psbt, address_cap: u32) -> bool {
    let cached_script_pubkeys = build_cached_script_pubkeys(wallet, address_cap);
    psbt.unsigned_tx
        .output
        .iter()
        .all(|tx_out| cached_script_pubkeys.contains(&tx_out.script_pubkey))
}

fn build_cached_script_pubkeys(synced_wallet: &Wallet, address_cap: u32) -> HashSet<ScriptBuf> {
    let mut cached_script_pubkeys = HashSet::with_capacity((address_cap * 2) as usize);

    for keychain in [KeychainKind::External, KeychainKind::Internal] {
        for index in 0..address_cap {
            cached_script_pubkeys.insert(
                synced_wallet
                    .peek_address(keychain, index)
                    .address
                    .script_pubkey(),
            );
        }
    }

    cached_script_pubkeys
}

fn script_belongs_to_wallet(synced_wallet: &Wallet, script: &ScriptBuf) -> bool {
    for keychain in [KeychainKind::External, KeychainKind::Internal] {
        for index in 0..CHECK_SCRIPT_NUM_CACHED_ADDRESSES {
            if &synced_wallet
                .peek_address(keychain, index)
                .address
                .script_pubkey()
                == script
            {
                return true;
            }
        }
    }

    false
}

pub fn is_psbt_addressed_to_attributable_wallet(
    wallet: &dyn AttributableWallet,
    psbt: &Psbt,
) -> Result<bool, BdkUtilError> {
    let Some(outputs) = psbt.get_all_outputs_as_spk_and_derivation() else {
        return Ok(false);
    };
    if outputs.is_empty() {
        return Ok(false);
    }
    for spk in outputs {
        if !wallet.is_my_psbt_address(&spk)? {
            return Ok(false);
        }
    }
    Ok(true)
}

fn get_unowned_output_iter<'a>(
    wallet: &'a dyn AttributableWallet,
    psbt: &'a Psbt,
) -> impl Iterator<Item = (usize, &'a bdk::bitcoin::TxOut)> + 'a {
    psbt.unsigned_tx
        .output
        .iter()
        .enumerate()
        .filter(|(idx, _output)| {
            // we want to filter OUT addresses that are ours
            // get_output_spk_and_derivation should be none, and then even if its some, is_my_psbt_address should be false
            // so construct the case where it would be our output and negate it.
            !psbt
                .get_output_spk_and_derivation(*idx)
                .is_some_and(|spk| wallet.is_my_psbt_address(&spk).is_ok_and(|x| x))
        })
}

pub fn get_total_outflow_for_psbt(wallet: &dyn AttributableWallet, psbt: &Psbt) -> u64 {
    get_unowned_output_iter(wallet, psbt)
        .map(|(_idx, output)| output.value.to_sat())
        .sum()
}

/// Economic amounts authorized when a wallet signs a PSBT.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct WalletDebit {
    /// Value sent to outputs not owned by the wallet.
    pub payment_amount: u64,
    /// Value paid to miners.
    pub fee_amount: u64,
    /// Total value removed from the wallet: payment plus fee.
    pub total_amount: u64,
    /// Value returned to wallet-owned outputs.
    pub change_amount: u64,
}

/// Returns the checked value removed from the wallet by this PSBT.
///
/// Mobile Pay requires every input to belong to the wallet, so total debit is wallet-owned input
/// value minus wallet-owned output value. This includes omitted change as miner fees. Segwit
/// signing commits to each `witness_utxo` value; when a full previous transaction is also present,
/// it is checked against both the referenced outpoint and the witness UTXO before either value is
/// used.
/// Before issuing a verification grant or disclosing amounts, also verify the app signatures
/// against these values with [`signature::verify_psbt_app_signatures`].
pub fn get_wallet_debit_for_psbt(
    wallet: &dyn AttributableWallet,
    psbt: &Psbt,
) -> Result<WalletDebit, BdkUtilError> {
    // Do not let zip truncate the input values or missing output maps hide change metadata.
    if psbt.inputs.len() != psbt.unsigned_tx.input.len()
        || psbt.outputs.len() != psbt.unsigned_tx.output.len()
    {
        return Err(BdkUtilError::PsbtInconsistentMaps);
    }
    if !wallet.all_inputs_are_from_self(psbt)? {
        return Err(BdkUtilError::PsbtInputDoesNotBelongToWallet);
    }

    let total_input_value = psbt.unsigned_tx.input.iter().zip(&psbt.inputs).try_fold(
        0u64,
        |total, (tx_input, psbt_input)| {
            let witness_utxo = psbt_input
                .witness_utxo
                .as_ref()
                .ok_or(BdkUtilError::MissingWitnessUtxo)?;

            if let Some(previous_transaction) = &psbt_input.non_witness_utxo {
                if previous_transaction.compute_txid() != tx_input.previous_output.txid {
                    return Err(BdkUtilError::InvalidNonWitnessUtxo);
                }
                let previous_output = previous_transaction
                    .output
                    .get(tx_input.previous_output.vout as usize)
                    .ok_or(BdkUtilError::InvalidNonWitnessUtxo)?;
                if previous_output != witness_utxo {
                    return Err(BdkUtilError::InconsistentUtxoData);
                }
            }

            total
                .checked_add(witness_utxo.value.to_sat())
                .ok_or(BdkUtilError::PsbtValueOverflow)
        },
    )?;

    let mut total_output_value = 0u64;
    let mut payment_amount = 0u64;
    let mut change_amount = 0u64;
    for (idx, output) in psbt.unsigned_tx.output.iter().enumerate() {
        let output_value = output.value.to_sat();
        total_output_value = total_output_value
            .checked_add(output_value)
            .ok_or(BdkUtilError::PsbtValueOverflow)?;

        let is_wallet_output = match psbt.get_output_spk_and_derivation(idx) {
            Some(spk) => wallet.is_my_psbt_address(&spk)?,
            None => false,
        };
        let classified_total = if is_wallet_output {
            &mut change_amount
        } else {
            &mut payment_amount
        };
        *classified_total = classified_total
            .checked_add(output_value)
            .ok_or(BdkUtilError::PsbtValueOverflow)?;
    }

    let fee_amount = total_input_value
        .checked_sub(total_output_value)
        .ok_or(BdkUtilError::PsbtOutputsExceedInputs)?;
    let total_amount = payment_amount
        .checked_add(fee_amount)
        .ok_or(BdkUtilError::PsbtValueOverflow)?;

    Ok(WalletDebit {
        payment_amount,
        fee_amount,
        total_amount,
        change_amount,
    })
}

pub fn get_outflow_addresses_for_psbt(
    wallet: &dyn AttributableWallet,
    psbt: &Psbt,
    network: Network,
) -> Result<Vec<String>, BdkUtilError> {
    let destination_addresses = get_unowned_output_iter(wallet, psbt)
        .map(|(_, output)| {
            Address::from_script(&output.script_pubkey, network)
                .map(|address| address.to_string())
                .map_err(|_| BdkUtilError::InvalidOutputAddressInPsbt)
        })
        .collect::<Result<Vec<String>, BdkUtilError>>()?;
    Ok(destination_addresses)
}

fn extend_descriptor_public_key(
    origin: &DescriptorPublicKey,
    path: &[ChildNumber],
) -> DescriptorPublicKey {
    match origin {
        DescriptorPublicKey::XPub(xpub) => DescriptorPublicKey::XPub(DescriptorXKey {
            derivation_path: xpub.derivation_path.extend(path),
            origin: xpub.origin.clone(),
            ..*xpub
        }),
        // TODO [W-5549] Don't panic when extending invalid DescriptorPublicKey variant
        _ => unreachable!("This branch should never be reached"),
    }
}

pub trait AttributableWallet {
    fn is_addressed_to_self(&self, psbt: &Psbt) -> Result<bool, BdkUtilError>;
    fn all_inputs_are_from_self(&self, psbt: &Psbt) -> Result<bool, BdkUtilError>;
    fn is_my_psbt_address(&self, spk: &SpkWithDerivationPaths) -> Result<bool, BdkUtilError>;
}

impl AttributableWallet for Wallet {
    /// Checks if all outputs in the PSBT are addressed to the wallet
    /// Depends on the derivation path being present in the PSBT
    /// Derivation path is present in the PSBT for outputs that belong to the originating descriptor
    fn is_addressed_to_self(&self, psbt: &Psbt) -> Result<bool, BdkUtilError> {
        if psbt.outputs.is_empty() {
            return Ok(false);
        }
        for output_spk in psbt
            .get_all_outputs_as_spk_and_derivation()
            .ok_or(BdkUtilError::MalformedDerivationPath)?
        {
            if !self.is_my_psbt_address(&output_spk)? {
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn all_inputs_are_from_self(&self, psbt: &Psbt) -> Result<bool, BdkUtilError> {
        for input_spk in psbt
            .get_all_inputs_as_spk_and_derivation()
            .ok_or(BdkUtilError::MissingWitnessUtxo)?
        {
            if !self.is_my_psbt_address(&input_spk)? {
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn is_my_psbt_address(&self, spk: &SpkWithDerivationPaths) -> Result<bool, BdkUtilError> {
        if let Some(first_entry) = spk.derivation_paths.first_key_value() {
            let first_derivation_path = first_entry.1.clone().1;
            let path_components: Vec<ChildNumber> = first_derivation_path.into();
            // all of our derivation paths have two unhardened components at the end ../[change]/index
            let index = match path_components
                .iter()
                .nth_back(0)
                .ok_or(BdkUtilError::MalformedDerivationPath)?
            {
                ChildNumber::Normal { index } => index,
                ChildNumber::Hardened { .. } => return Err(BdkUtilError::MalformedDerivationPath),
            };
            let is_change = match path_components
                .iter()
                .nth_back(1)
                .ok_or(BdkUtilError::MalformedDerivationPath)?
            {
                ChildNumber::Normal { index } => *index == 1,
                ChildNumber::Hardened { .. } => return Err(BdkUtilError::MalformedDerivationPath),
            };

            let keychain = if is_change {
                KeychainKind::Internal
            } else {
                KeychainKind::External
            };
            let derived_address = self.peek_address(keychain, *index);

            Ok(derived_address.address.script_pubkey() == spk.script_pubkey.clone())
        } else {
            Ok(false)
        }
    }
}

/// Helper type that contains a scriptpubkey (address) along with any derivation paths associated with it
/// It is intended to be used when pulling inputs or outputs from a PSBT and checking if they are owned
/// by a particular wallet.
///
/// Additionally, it contains a witness_script and proprietary map. These are used to verify ownership
/// of the output when using Chaincode Delegation.
#[derive(Debug)]
pub struct SpkWithDerivationPaths {
    pub script_pubkey: ScriptBuf,
    pub derivation_paths: BTreeMap<SecpPublicKey, KeySource>,
    pub witness_script: Option<ScriptBuf>,
    pub proprietary: BTreeMap<ProprietaryKey, Vec<u8>>,
}

/// PSBTs contain origin information and scriptpubkeys for inputs and outputs that are owned by our wallet.
/// PsbtWithDerivation is a helper trait that makes it easier to get all that information for checking ownership.
/// Outputs that are not owned by our wallet will be missing derivation paths.
/// Likewise, the scriptpubkey on an input comes from the witness_utxo, which is only populated if the
/// wallet had the UTXO information at construction-time. So all of these methods return Options.
pub trait PsbtWithDerivation {
    fn get_input_spk_and_derivation(&self, idx: usize) -> Option<SpkWithDerivationPaths>;
    fn get_all_inputs_as_spk_and_derivation(&self) -> Option<Vec<SpkWithDerivationPaths>>;
    fn get_output_spk_and_derivation(&self, idx: usize) -> Option<SpkWithDerivationPaths>;
    fn get_all_outputs_as_spk_and_derivation(&self) -> Option<Vec<SpkWithDerivationPaths>>;
}

impl PsbtWithDerivation for Psbt {
    fn get_input_spk_and_derivation(&self, idx: usize) -> Option<SpkWithDerivationPaths> {
        let input = self.inputs.get(idx)?;
        Some(SpkWithDerivationPaths {
            script_pubkey: input.witness_utxo.clone()?.script_pubkey,
            derivation_paths: input.bip32_derivation.clone(),
            witness_script: input.witness_script.clone(),
            proprietary: input.proprietary.clone(),
        })
    }

    fn get_all_inputs_as_spk_and_derivation(&self) -> Option<Vec<SpkWithDerivationPaths>> {
        let mut res = Vec::new();
        for (idx, _) in self.inputs.iter().enumerate() {
            res.push(self.get_input_spk_and_derivation(idx)?);
        }
        Some(res)
    }

    fn get_output_spk_and_derivation(&self, idx: usize) -> Option<SpkWithDerivationPaths> {
        let txout = self.unsigned_tx.output.get(idx)?;
        let output = self.outputs.get(idx)?;
        Some(SpkWithDerivationPaths {
            script_pubkey: txout.script_pubkey.clone(),
            derivation_paths: output.bip32_derivation.clone(),
            witness_script: output.witness_script.clone(),
            proprietary: output.proprietary.clone(),
        })
    }

    fn get_all_outputs_as_spk_and_derivation(&self) -> Option<Vec<SpkWithDerivationPaths>> {
        let mut res = Vec::new();
        for (idx, _) in self.outputs.iter().enumerate() {
            res.push(self.get_output_spk_and_derivation(idx)?);
        }
        Some(res)
    }
}

pub fn treasury_fund_address(address: &Address, amount: Amount) -> Txid {
    let wallet_name = env::var("BITCOIND_RPC_WALLET_NAME").unwrap_or("testwallet".to_string());
    let rpc_client = generate_rpc_client(Some(wallet_name));

    rpc_client
        .send_to_address(address, amount, None, None, None, None, None, None)
        .expect("Failed to send to address")
}

pub fn generate_block(
    num_blocks: u64,
    address_str: &Address,
) -> Result<Vec<BlockHash>, Box<dyn std::error::Error>> {
    let wallet_name = env::var("BITCOIND_RPC_WALLET_NAME").unwrap_or("testwallet".to_string());
    let rpc_client = generate_rpc_client(Some(wallet_name));

    let block_hashes = rpc_client.generate_to_address(num_blocks, address_str)?;
    Ok(block_hashes)
}

/// For tests that mine regtest blocks or read the regtest mempool: holds an exclusive lock on
/// a file in the temp directory until the returned file is dropped, so such tests run one at a
/// time. nextest runs each test in its own process, so an in-process mutex would not keep them
/// apart.
pub fn regtest_lock() -> std::fs::File {
    let file = std::fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(env::temp_dir().join("bitkey-server-regtest.lock"))
        .expect("Failed to open the regtest lock file");
    file.lock().expect("Failed to lock the regtest lock file");
    file
}

pub fn generate_rpc_client(wallet_name: Option<String>) -> Client {
    let url = if let Some(wallet_name) = wallet_name {
        format!(
            "{}/wallet/{}",
            env::var("REGTEST_BITCOIND_SERVER_URI").unwrap_or("127.0.0.1:18443".to_string()),
            wallet_name
        )
    } else {
        env::var("REGTEST_BITCOIND_SERVER_URI").unwrap_or("127.0.0.1:18443".to_string())
    };
    Client::new(
        &url,
        Auth::UserPass(
            env::var("BITCOIND_RPC_USER").unwrap_or("test".to_string()),
            env::var("BITCOIND_RPC_PASSWORD").unwrap_or("test".to_string()),
        ),
    )
    .expect("Failed to load client")
}

pub struct ChaincodeDelegationPsbt {
    psbt: Psbt,
}

impl ChaincodeDelegationPsbt {
    pub fn new(psbt: &Psbt, participant_public_keys: Vec<SecpPublicKey>) -> anyhow::Result<Self> {
        let proprietary_keys: Vec<ProprietaryKey> = participant_public_keys
            .iter()
            .map(|pk| ProprietaryKey {
                prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
                subtype: PROPRIETARY_KEY_SUBTYPE,
                key: pk.serialize().to_vec(),
            })
            .collect();

        for input in psbt.inputs.iter() {
            for proprietary_key in proprietary_keys.iter() {
                if !input.proprietary.contains_key(proprietary_key) {
                    return Err(anyhow::anyhow!(
                        "Input does not have tweak for participant public key: {proprietary_key:?}"
                    ));
                }
            }
        }

        Ok(Self { psbt: psbt.clone() })
    }
}

pub struct ChaincodeDelegationCollaboratorWallet {
    server_public_key: SecpPublicKey,
    app_public_key: SecpPublicKey,
    hardware_public_key: SecpPublicKey,
}

impl ChaincodeDelegationCollaboratorWallet {
    pub fn new(
        server_public_key: SecpPublicKey,
        app_public_key: SecpPublicKey,
        hardware_public_key: SecpPublicKey,
    ) -> Self {
        Self {
            server_public_key,
            app_public_key,
            hardware_public_key,
        }
    }
}

impl ChaincodeDelegationCollaboratorWallet {
    pub fn chaincode_delegation_psbt(
        &self,
        psbt: &Psbt,
    ) -> anyhow::Result<ChaincodeDelegationPsbt> {
        ChaincodeDelegationPsbt::new(psbt, self.participant_public_keys().to_vec())
    }

    pub fn get_outflow_for_psbt(&self, ccd_psbt: &ChaincodeDelegationPsbt) -> anyhow::Result<u64> {
        let mut outflow = 0u64;

        for output in self.filter_outputs_by_witness_script(&ccd_psbt.psbt, false)? {
            outflow = outflow
                .checked_add(output.value.to_sat())
                .ok_or_else(|| anyhow::anyhow!("Outflow overflow"))?;
        }

        Ok(outflow)
    }

    /// Total value of outputs classified as change back to the wallet: the
    /// complement of [`Self::get_outflow_for_psbt`].
    pub fn get_change_for_psbt(&self, ccd_psbt: &ChaincodeDelegationPsbt) -> anyhow::Result<u64> {
        let mut change = 0u64;

        for output in self.filter_outputs_by_witness_script(&ccd_psbt.psbt, true)? {
            change = change
                .checked_add(output.value.to_sat())
                .ok_or_else(|| anyhow::anyhow!("Change overflow"))?;
        }

        Ok(change)
    }

    fn filter_outputs_by_witness_script(
        &self,
        psbt: &Psbt,
        is_change: bool,
    ) -> anyhow::Result<Vec<TxOut>> {
        let mut outputs = vec![];

        for (output_idx, tx_output) in psbt.unsigned_tx.output.iter().enumerate() {
            let is_change_output = self.change_output_tweaks(psbt, output_idx)?.is_some();

            if is_change_output == is_change {
                outputs.push(tx_output.clone());
            }
        }

        Ok(outputs)
    }

    /// Return the exact app/hardware/server subtype-0 triple only for outputs that
    /// pass the existing scriptPubKey AND witness-script ownership checks. Missing
    /// witness metadata is outflow; malformed descriptor data remains an error.
    /// Change-proof verification must use this triple, never classify by proof alone.
    pub fn change_output_tweaks(
        &self,
        psbt: &Psbt,
        output_idx: usize,
    ) -> anyhow::Result<Option<[Scalar; 3]>> {
        let Some(output) = psbt.outputs.get(output_idx) else {
            return Ok(None);
        };
        let Some(witness_script) = &output.witness_script else {
            return Ok(None);
        };
        let Some(tx_output) = psbt.unsigned_tx.output.get(output_idx) else {
            return Ok(None);
        };
        let tweaks = self
            .tweaks_from_proprietary(&output.proprietary)
            .ok_or_else(|| anyhow::anyhow!("Failed to generate expected output descriptor"))?;
        let descriptor = self
            .expected_descriptor_from_tweaks(&tweaks)
            .ok_or_else(|| anyhow::anyhow!("Failed to generate expected output descriptor"))?;
        let expected_script = descriptor
            .script_code()
            .expect("Failed to generate expected output descriptor script code");
        Ok((descriptor.script_pubkey() == tx_output.script_pubkey
            && &expected_script == witness_script)
            .then_some(tweaks))
    }

    fn expected_descriptor_from_proprietary(
        &self,
        prop: &BTreeMap<ProprietaryKey, Vec<u8>>,
    ) -> Option<Descriptor<SecpPublicKey>> {
        self.expected_descriptor_from_tweaks(&self.tweaks_from_proprietary(prop)?)
    }

    fn tweaks_from_proprietary(
        &self,
        prop: &BTreeMap<ProprietaryKey, Vec<u8>>,
    ) -> Option<[Scalar; 3]> {
        let mut tweaks = [Scalar::ZERO; 3];
        for (index, key) in [
            self.app_public_key,
            self.hardware_public_key,
            self.server_public_key,
        ]
        .iter()
        .enumerate()
        {
            let bytes = prop.get(&ProprietaryKey {
                prefix: PROPRIETARY_KEY_PREFIX.to_vec(),
                subtype: PROPRIETARY_KEY_SUBTYPE,
                key: key.serialize().to_vec(),
            })?;
            tweaks[index] = Scalar::from_be_bytes(bytes.as_slice().try_into().ok()?).ok()?;
        }
        Some(tweaks)
    }

    fn expected_descriptor_from_tweaks(
        &self,
        tweaks: &[Scalar; 3],
    ) -> Option<Descriptor<SecpPublicKey>> {
        let secp = Secp256k1::new();
        let tweaked = [
            self.app_public_key,
            self.hardware_public_key,
            self.server_public_key,
        ]
        .iter()
        .zip(tweaks)
        .map(|(key, tweak)| key.add_exp_tweak(&secp, tweak).ok())
        .collect::<Option<Vec<_>>>()?;
        Descriptor::new_wsh_sortedmulti(2, tweaked).ok()
    }

    fn participant_public_keys(&self) -> [SecpPublicKey; 3] {
        [
            self.server_public_key,
            self.app_public_key,
            self.hardware_public_key,
        ]
    }
}

impl AttributableWallet for ChaincodeDelegationCollaboratorWallet {
    fn is_my_psbt_address(&self, spk: &SpkWithDerivationPaths) -> Result<bool, BdkUtilError> {
        // Chain code delegation requires a witness script and proprietary tweaks to verify ownership.
        let Some(witness_script) = &spk.witness_script else {
            return Ok(false);
        };

        let Some(desc) = self.expected_descriptor_from_proprietary(&spk.proprietary) else {
            return Ok(false);
        };

        // Compare derived scriptPubKey and witness script.
        let expected_ws = match desc.explicit_script() {
            Ok(script) => script,
            Err(_) => return Ok(false),
        };

        let expected_spk = desc.script_pubkey();
        Ok(expected_spk == spk.script_pubkey && &expected_ws == witness_script)
    }

    fn is_addressed_to_self(&self, psbt: &Psbt) -> Result<bool, BdkUtilError> {
        // Parity with Wallet<D> impl: empty outputs => false
        let Some(outputs) = psbt.get_all_outputs_as_spk_and_derivation() else {
            return Ok(false);
        };
        if outputs.is_empty() {
            return Ok(false);
        }
        for spk in outputs {
            if !self.is_my_psbt_address(&spk)? {
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn all_inputs_are_from_self(&self, psbt: &Psbt) -> Result<bool, BdkUtilError> {
        // Parity: error if we can't access witness UTXOs for inputs
        let inputs = psbt
            .get_all_inputs_as_spk_and_derivation()
            .ok_or(BdkUtilError::MissingWitnessUtxo)?;
        for spk in inputs {
            if !self.is_my_psbt_address(&spk)? {
                return Ok(false);
            }
        }
        Ok(true)
    }
}

#[cfg(test)]
pub mod tests {
    use bdk_electrum::electrum_client;
    use bdk_wallet::bitcoin::absolute::LockTime;
    use bdk_wallet::bitcoin::bip32::Xpriv;
    use bdk_wallet::bitcoin::hashes::Hash;
    use bdk_wallet::bitcoin::psbt::Psbt as BitcoinPsbt;
    use bdk_wallet::bitcoin::transaction::Version;
    use bdk_wallet::bitcoin::{Amount, FeeRate, Network, Sequence, Transaction};
    use bdk_wallet::bitcoin::{BlockHash, OutPoint, TxOut};
    use bdk_wallet::chain::BlockId;
    use bdk_wallet::keys::GeneratableKey;
    use bdk_wallet::template::{Bip84, DescriptorTemplate};
    use bdk_wallet::test_utils::{insert_checkpoint, insert_tx};
    use bdk_wallet::{KeychainKind, SignOptions, TxOrdering, Wallet};
    use rstest::rstest;
    use serde_json::json;

    use errors::{ApiError, ErrorCode};

    use bdk_bitcoind_rpc::bitcoincore_rpc::{Client, RpcApi};
    use bdk_wallet::bitcoin::Address;

    use super::{already_confirmed_message, broadcast_with, psbt_outputs_within_address_cap};
    use crate::error::BdkUtilError;
    use crate::{
        generate_block, generate_rpc_client, get_electrum_server, get_outflow_addresses_for_psbt,
        get_wallet_debit_for_psbt, regtest_lock, treasury_fund_address, AttributableWallet,
        ElectrumRpcUris, PsbtWithDerivation, WalletDebit,
    };

    pub fn get_fake_prefunded_wallet(total_funds: u64) -> Wallet {
        let xprv = Xpriv::generate(()).unwrap();

        // Create descriptors using the Bip84 template
        let external_descriptor = Bip84(xprv.clone(), KeychainKind::External)
            .build(Network::Signet)
            .unwrap();

        let internal_descriptor = Bip84(xprv, KeychainKind::Internal)
            .build(Network::Signet)
            .unwrap();

        let mut wallet = Wallet::create(external_descriptor, internal_descriptor)
            .network(Network::Signet)
            .create_wallet_no_persist()
            .expect("must create wallet");

        // Get an address to fund
        let address = wallet.reveal_next_address(KeychainKind::External).address;

        // Create a fake transaction with the specified amount
        let tx = Transaction {
            version: Version::ONE,
            lock_time: LockTime::ZERO,
            input: vec![],
            output: vec![TxOut {
                value: Amount::from_sat(total_funds),
                script_pubkey: address.script_pubkey(),
            }],
        };

        let txid = tx.compute_txid();

        insert_checkpoint(
            &mut wallet,
            BlockId {
                height: 100,
                hash: BlockHash::all_zeros(),
            },
        );
        insert_tx(&mut wallet, tx);

        wallet.insert_txout(
            OutPoint { txid, vout: 0 },
            TxOut {
                value: Amount::from_sat(total_funds),
                script_pubkey: address.script_pubkey(),
            },
        );

        wallet
    }

    #[test]
    fn test_psbt_input_validation_works() {
        let mut wallet = get_fake_prefunded_wallet(50_000);
        let address = wallet.reveal_next_address(KeychainKind::External).address;

        let mut builder = wallet.build_tx();
        builder.add_recipient(address.script_pubkey(), Amount::from_sat(1000));
        let psbt = builder.finish().unwrap();
        assert_eq!(psbt.inputs.len(), 1); // make sure we have an input
                                          // check the individial input
        assert!(wallet
            .is_my_psbt_address(&psbt.get_input_spk_and_derivation(0).unwrap())
            .unwrap());

        // check the easy way
        assert!(wallet.all_inputs_are_from_self(&psbt).unwrap());
    }

    #[test]
    fn wallet_debit_counts_omitted_change_as_fee() {
        let mut wallet = get_fake_prefunded_wallet(50_000);
        let mut recipient = get_fake_prefunded_wallet(50_000);
        let recipient_address = recipient
            .reveal_next_address(KeychainKind::External)
            .address;

        let mut builder = wallet.build_tx();
        builder.add_recipient(recipient_address.script_pubkey(), Amount::from_sat(1_000));
        let mut psbt = builder.finish().unwrap();
        let change_index = psbt
            .unsigned_tx
            .output
            .iter()
            .enumerate()
            .find_map(|(idx, _)| {
                psbt.get_output_spk_and_derivation(idx)
                    .filter(|spk| wallet.is_my_psbt_address(spk).unwrap())
                    .map(|_| idx)
            })
            .unwrap();
        psbt.unsigned_tx.output.remove(change_index);
        psbt.outputs.remove(change_index);

        assert_eq!(
            get_wallet_debit_for_psbt(&wallet, &psbt).unwrap(),
            WalletDebit {
                payment_amount: 1_000,
                fee_amount: 49_000,
                total_amount: 50_000,
                change_amount: 0,
            }
        );
    }

    #[test]
    fn wallet_debit_rejects_missing_invalid_and_inconsistent_prevouts() {
        let mut wallet = get_fake_prefunded_wallet(50_000);
        let address = wallet.reveal_next_address(KeychainKind::External).address;
        let mut builder = wallet.build_tx();
        builder.add_recipient(address.script_pubkey(), Amount::from_sat(1_000));
        let psbt = builder.finish().unwrap();

        let mut missing = psbt.clone();
        missing.inputs[0].witness_utxo = None;
        assert!(matches!(
            get_wallet_debit_for_psbt(&wallet, &missing),
            Err(BdkUtilError::MissingWitnessUtxo)
        ));

        let mut invalid = psbt.clone();
        invalid.inputs[0].non_witness_utxo = Some(Transaction {
            version: Version::ONE,
            lock_time: LockTime::Blocks(
                bdk_wallet::bitcoin::absolute::Height::from_consensus(1).unwrap(),
            ),
            input: vec![],
            output: vec![invalid.inputs[0].witness_utxo.clone().unwrap()],
        });
        assert!(matches!(
            get_wallet_debit_for_psbt(&wallet, &invalid),
            Err(BdkUtilError::InvalidNonWitnessUtxo)
        ));

        // A matching txid is insufficient when the referenced output index does not exist.
        invalid.unsigned_tx.input[0].previous_output = OutPoint {
            txid: invalid.inputs[0]
                .non_witness_utxo
                .as_ref()
                .unwrap()
                .compute_txid(),
            vout: 1,
        };
        assert!(matches!(
            get_wallet_debit_for_psbt(&wallet, &invalid),
            Err(BdkUtilError::InvalidNonWitnessUtxo)
        ));

        let mut inconsistent = psbt;
        let previous_transaction = Transaction {
            version: Version::ONE,
            lock_time: LockTime::ZERO,
            input: vec![],
            output: vec![inconsistent.inputs[0].witness_utxo.clone().unwrap()],
        };
        inconsistent.unsigned_tx.input[0].previous_output = OutPoint {
            txid: previous_transaction.compute_txid(),
            vout: 0,
        };
        inconsistent.inputs[0].non_witness_utxo = Some(previous_transaction);
        inconsistent.inputs[0].witness_utxo.as_mut().unwrap().value = Amount::from_sat(49_999);
        assert!(matches!(
            get_wallet_debit_for_psbt(&wallet, &inconsistent),
            Err(BdkUtilError::InconsistentUtxoData)
        ));
    }

    #[test]
    fn wallet_debit_rejects_value_overflow() {
        let mut wallet = get_fake_prefunded_wallet(50_000);
        let address = wallet.reveal_next_address(KeychainKind::External).address;
        let mut builder = wallet.build_tx();
        builder.add_recipient(address.script_pubkey(), Amount::from_sat(1_000));
        let mut psbt = builder.finish().unwrap();
        let mut second_input = psbt.inputs[0].clone();
        psbt.inputs[0].non_witness_utxo = None;
        second_input.non_witness_utxo = None;
        psbt.inputs[0].witness_utxo.as_mut().unwrap().value = Amount::from_sat(u64::MAX);
        second_input.witness_utxo.as_mut().unwrap().value = Amount::from_sat(1);
        psbt.inputs.push(second_input);
        psbt.unsigned_tx
            .input
            .push(psbt.unsigned_tx.input[0].clone());

        assert!(matches!(
            get_wallet_debit_for_psbt(&wallet, &psbt),
            Err(BdkUtilError::PsbtValueOverflow)
        ));
    }

    fn wallet_debit_fixture() -> (Wallet, BitcoinPsbt) {
        let mut wallet = get_fake_prefunded_wallet(50_000);
        let mut recipient = get_fake_prefunded_wallet(1_000);
        let mut builder = wallet.build_tx();
        builder.add_recipient(
            recipient
                .next_unused_address(KeychainKind::External)
                .address
                .script_pubkey(),
            Amount::from_sat(1_000),
        );
        let psbt = builder.finish().unwrap();
        (wallet, psbt)
    }

    #[test]
    fn wallet_debit_counts_payment_and_fee_with_change() {
        let (wallet, mut psbt) = wallet_debit_fixture();
        let fee = psbt.fee().unwrap().to_sat();
        let expected = WalletDebit {
            payment_amount: 1_000,
            fee_amount: fee,
            total_amount: 1_000 + fee,
            change_amount: 49_000 - fee,
        };
        assert_eq!(get_wallet_debit_for_psbt(&wallet, &psbt).unwrap(), expected);

        // Segwit input amounts remain usable when only witness UTXO data is supplied.
        psbt.inputs[0].non_witness_utxo = None;
        assert_eq!(get_wallet_debit_for_psbt(&wallet, &psbt).unwrap(), expected);
    }

    #[test]
    fn wallet_debit_rejects_foreign_inputs() {
        let (_, psbt) = wallet_debit_fixture();
        let other_wallet = get_fake_prefunded_wallet(50_000);
        assert!(matches!(
            get_wallet_debit_for_psbt(&other_wallet, &psbt),
            Err(BdkUtilError::PsbtInputDoesNotBelongToWallet)
        ));
    }

    #[test]
    fn wallet_debit_rejects_mismatched_psbt_maps() {
        let (wallet, psbt) = wallet_debit_fixture();
        let mut missing_input = psbt.clone();
        missing_input.inputs.pop();
        let mut extra_input = psbt.clone();
        extra_input.inputs.push(psbt.inputs[0].clone());
        let mut missing_output = psbt.clone();
        missing_output.outputs.pop();
        let mut extra_output = psbt.clone();
        extra_output.outputs.push(psbt.outputs[0].clone());

        for malformed in [missing_input, extra_input, missing_output, extra_output] {
            assert!(matches!(
                get_wallet_debit_for_psbt(&wallet, &malformed),
                Err(BdkUtilError::PsbtInconsistentMaps)
            ));
        }
    }

    #[test]
    fn wallet_debit_rejects_outputs_above_inputs_and_output_overflow() {
        let (wallet, mut psbt) = wallet_debit_fixture();
        psbt.unsigned_tx.output[0].value = Amount::from_sat(50_001);
        assert!(matches!(
            get_wallet_debit_for_psbt(&wallet, &psbt),
            Err(BdkUtilError::PsbtOutputsExceedInputs)
        ));

        psbt.unsigned_tx.output[0].value = Amount::from_sat(u64::MAX);
        assert!(matches!(
            get_wallet_debit_for_psbt(&wallet, &psbt),
            Err(BdkUtilError::PsbtValueOverflow)
        ));
    }

    #[test]
    fn test_psbt_outflow_address_works() {
        let mut wallet = get_fake_prefunded_wallet(50_000);
        let mut recipient = get_fake_prefunded_wallet(50_000);
        let recipient_address = recipient
            .reveal_next_address(KeychainKind::External)
            .address;
        let recipient_script_pubkey = recipient_address.script_pubkey();

        let mut builder = wallet.build_tx();
        builder.add_recipient(recipient_script_pubkey.clone(), Amount::from_sat(1000));
        let psbt = builder.finish().unwrap();
        assert_eq!(psbt.inputs.len(), 1); // make sure we have an input
        assert_eq!(psbt.outputs.len(), 2); // we should have one output to our recipient, one for change

        let outflow_addresses =
            get_outflow_addresses_for_psbt(&wallet, &psbt, Network::Signet).unwrap();
        assert_eq!(outflow_addresses.len(), 1);
        assert_eq!(outflow_addresses[0], recipient_address.to_string());

        let mut builder = wallet.build_tx();
        builder.ordering(TxOrdering::Untouched); // We are going to be looking at specific outputs, so don't reshuffle the ordering
                                                 // coins to self
        let recipient_address_1 = recipient
            .reveal_next_address(KeychainKind::External)
            .address;
        let recipient_script_pubkey_1 = recipient_address_1.script_pubkey();
        let recipient_address_2 = recipient
            .reveal_next_address(KeychainKind::External)
            .address;
        let recipient_script_pubkey_2 = recipient_address_2.script_pubkey();
        builder.add_recipient(recipient_script_pubkey_1.clone(), Amount::from_sat(1000));
        // coins to another wallet
        builder.add_recipient(recipient_script_pubkey_2.clone(), Amount::from_sat(1000));
        let psbt = builder.finish().unwrap();
        assert_eq!(psbt.inputs.len(), 1); // make sure we have an input
        assert_eq!(psbt.outputs.len(), 3); // we should have two outputs for the recipient, one for change

        let outflow_addresses =
            get_outflow_addresses_for_psbt(&wallet, &psbt, Network::Signet).unwrap();
        assert_eq!(outflow_addresses.len(), 2);
        assert_eq!(outflow_addresses[0], recipient_address_1.to_string());
        assert_eq!(outflow_addresses[1], recipient_address_2.to_string());
    }

    #[test]
    fn test_psbt_output_validation_works() {
        let mut wallet = get_fake_prefunded_wallet(50_000);
        let mut recipient = get_fake_prefunded_wallet(50_000);

        // Builder construction creates a mutable borrow, so we need to get the script pubkey before the borrow is dropped
        let wallet_script_pubkey = wallet
            .reveal_next_address(KeychainKind::External)
            .address
            .script_pubkey();
        let recipient_script_pubkey = recipient
            .reveal_next_address(KeychainKind::External)
            .address
            .script_pubkey();

        let mut builder = wallet.build_tx();
        builder.ordering(TxOrdering::Untouched); // We are going to be looking at specific outputs, so don't reshuffle the ordering
                                                 // coins to self
        builder.add_recipient(wallet_script_pubkey, Amount::from_sat(1000));
        // coins to another wallet
        builder.add_recipient(recipient_script_pubkey, Amount::from_sat(1000));
        let psbt = builder.finish().unwrap();
        assert_eq!(psbt.inputs.len(), 1); // make sure we have an input
        assert_eq!(psbt.outputs.len(), 3); // we should have one output for our self-spend, one for the recipient, one for change

        assert!(!wallet.is_addressed_to_self(&psbt).unwrap());

        assert!(wallet
            .is_my_psbt_address(&psbt.get_output_spk_and_derivation(0).unwrap())
            .is_ok_and(|_| true));
        assert!(wallet
            .is_my_psbt_address(&psbt.get_output_spk_and_derivation(1).unwrap())
            .is_ok_and(|result| !result));
    }

    #[test]
    fn test_checking_self_spends_works() {
        let mut wallet = get_fake_prefunded_wallet(50_0000);

        let wallet_script_pubkey = wallet
            .reveal_next_address(KeychainKind::External)
            .address
            .script_pubkey();

        let mut builder = wallet.build_tx();
        // coins to self
        builder.add_recipient(wallet_script_pubkey, Amount::from_sat(1000));
        let psbt = builder.finish().unwrap();
        assert_eq!(psbt.inputs.len(), 1); // make sure we have an input
        assert_eq!(psbt.outputs.len(), 2); // we should have one output for our self-spend, one for change
        assert!(wallet.is_addressed_to_self(&psbt).unwrap());
    }

    // The destination wallet is never synced, so the check finds its
    // addresses by deriving them from the descriptor. The last index below
    // the cap is accepted and the cap itself is not.
    #[rstest]
    #[case::external_last(KeychainKind::External, 2, true)]
    #[case::internal_last(KeychainKind::Internal, 2, true)]
    #[case::external_cap(KeychainKind::External, 3, false)]
    #[case::internal_cap(KeychainKind::Internal, 3, false)]
    fn psbt_outputs_within_address_cap_stops_at_the_cap(
        #[case] keychain: KeychainKind,
        #[case] index: u32,
        #[case] accepted: bool,
    ) {
        let xprv = Xpriv::generate(()).unwrap();
        let destination_wallet = Wallet::create(
            Bip84(xprv.clone(), KeychainKind::External)
                .build(Network::Signet)
                .unwrap(),
            Bip84(xprv, KeychainKind::Internal)
                .build(Network::Signet)
                .unwrap(),
        )
        .network(Network::Signet)
        .create_wallet_no_persist()
        .unwrap();
        let destination_script = destination_wallet
            .peek_address(keychain, index)
            .address
            .script_pubkey();

        // Send everything to the one destination address, so the PSBT has a
        // single output and no change output.
        let mut source_wallet = get_fake_prefunded_wallet(50_000);
        let mut builder = source_wallet.build_tx();
        builder.drain_wallet().drain_to(destination_script.clone());
        let psbt = builder.finish().unwrap();
        assert_eq!(psbt.unsigned_tx.output.len(), 1);
        assert_eq!(psbt.unsigned_tx.output[0].script_pubkey, destination_script);

        assert_eq!(
            psbt_outputs_within_address_cap(&destination_wallet, &psbt, 3),
            accepted
        );
    }

    #[test]
    fn test_get_electrum_server() {
        let rpc_uris = ElectrumRpcUris {
            mainnet: "ssl://testelectrumserver1.wallet.build:50002".to_string(),
            testnet: "ssl://testelectrumserver2.wallet.build:50002".to_string(),
            signet: "ssl://testelectrumserver3.wallet.build:50002".to_string(),
        };
        assert!(get_electrum_server(Network::Bitcoin, &rpc_uris).is_ok());
        assert!(get_electrum_server(Network::Testnet, &rpc_uris).is_ok());
        assert!(get_electrum_server(Network::Signet, &rpc_uris).is_ok());
        assert!(get_electrum_server(Network::Regtest, &rpc_uris).is_err());
    }

    // Cases marked "signet" use the envelope the signet Electrum server returned when
    // confirmed transactions were re-broadcast by hand (2026-10-21). That server runs Bitcoin
    // Core v28.0 or later, so its "already confirmed" text is "Transaction outputs already in
    // utxo set". Core v25.0 to v27.x send "Transaction already in block chain" instead (the
    // regtest bitcoind in docker-compose-bitcoin.base.yml is v25.0); that case and the two
    // mempool-conflict cases are bitcoind v25 texts put inside the same envelope. The
    // "code_only" case is an unknown text with bitcoind's -27 code, and "text_only" is the text
    // in an envelope with no bitcoind code. The regtest tests below check the real text bitcoind
    // sends.
    #[rstest]
    #[case::bad_txns_inputs_missingorspent(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: sendrawtransaction RPC error: {\"code\":-25,\"message\":\"bad-txns-inputs-missingorspent\"}"})), Err(BdkUtilError::TransactionInputAlreadySpentError))]
    #[case::bad_txns_inputs_missingorspent_signet(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-25,\"message\":\"bad-txns-inputs-missingorspent\"}"})), Err(BdkUtilError::TransactionInputAlreadySpentError))]
    #[case::min_relay_fee_not_met(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-26,\"message\":\"min relay fee not met, 189 < 293\"}"})), Err(BdkUtilError::MinRelayFeeNotMetError))]
    // Already confirmed is a success.
    #[case::already_in_utxo_set_signet(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-27,\"message\":\"Transaction outputs already in utxo set\"}"})), Ok(()))]
    #[case::already_in_utxo_set_code_only(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-27,\"message\":\"some future wording\"}"})), Ok(()))]
    #[case::already_in_utxo_set_text_only(electrum_client::Error::Protocol(json!({"code":1,"message":"the transaction was rejected by network rules.\n\nTransaction outputs already in utxo set\n"})), Ok(()))]
    #[case::already_in_block_chain_core_v25(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-27,\"message\":\"Transaction already in block chain\"}"})), Ok(()))]
    // Mempool conflicts.
    #[case::mempool_conflict_no_rbf(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-26,\"message\":\"txn-mempool-conflict\"}"})), Err(BdkUtilError::TransactionConflictError))]
    #[case::mempool_conflict_rbf_insufficient_fee(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-26,\"message\":\"insufficient fee, rejecting replacement 1111111111111111111111111111111111111111111111111111111111111111; new feerate 0.00002000 BTC/kvB <= old feerate 0.00010000 BTC/kvB\"}"})), Err(BdkUtilError::TransactionConflictError))]
    // Unrelated errors must keep failing, including other -26 policy rejections.
    #[case::other_minus_26_mempool_min_fee(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-26,\"message\":\"mempool min fee not met, 100 < 1000\"}"})), Err(BdkUtilError::TransactionBroadcastError(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-26,\"message\":\"mempool min fee not met, 100 < 1000\"}"})))))]
    #[case::other_minus_26_script_verify(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-26,\"message\":\"non-mandatory-script-verify-flag (Witness program hash mismatch)\"}"})), Err(BdkUtilError::TransactionBroadcastError(electrum_client::Error::Protocol(json!({"code":-32603,"message":"sendrawtransaction RPC error: {\"code\":-26,\"message\":\"non-mandatory-script-verify-flag (Witness program hash mismatch)\"}"})))))]
    #[case::generic_protocol_error(electrum_client::Error::Protocol(json!({"code": -77, "message": "Fail"})), Err(BdkUtilError::TransactionBroadcastError(electrum_client::Error::Protocol(json!({"code": -77, "message": "Fail"})))))]
    #[case::connection_error(
        connection_refused(),
        Err(BdkUtilError::TransactionBroadcastError(connection_refused()))
    )]
    #[test]
    fn test_broadcast_maps_electrum_errors(
        #[case] error: electrum_client::Error,
        #[case] expected: Result<(), BdkUtilError>,
    ) {
        let tx = Transaction {
            version: Version::ONE,
            lock_time: LockTime::ZERO,
            input: vec![],
            output: vec![],
        };
        let mut psbt = BitcoinPsbt::from_unsigned_tx(tx).unwrap();
        let actual = broadcast_with(&mut psbt, |_tx| Err(error));
        match (&actual, &expected) {
            (Ok(()), Ok(())) => {}
            (Err(actual), Err(expected)) => {
                assert_eq!(actual.to_string(), expected.to_string());
                // The wire code must be the same, too.
                assert_eq!(error_code_of(actual), error_code_of(expected));
            }
            _ => panic!("expected {expected:?}, got {actual:?}"),
        }
    }

    fn error_code_of(error: &BdkUtilError) -> ErrorCode {
        match ApiError::from(error) {
            ApiError::Specific { code, .. } => code,
            ApiError::GenericInternalApplicationError(_) => ErrorCode::InternalServerError,
            ApiError::GenericBadRequest(_) => ErrorCode::BadRequest,
            ApiError::GenericConflict(_) => ErrorCode::Conflict,
            other => panic!("unexpected ApiError: {other:?}"),
        }
    }

    #[test]
    fn test_broadcast_conflict_codes_are_distinct_wire_codes() {
        let already_spent = error_code_of(&BdkUtilError::TransactionInputAlreadySpentError);
        let conflict = error_code_of(&BdkUtilError::TransactionConflictError);
        assert_ne!(already_spent, conflict);
        assert_ne!(already_spent, ErrorCode::Conflict);
        assert_ne!(conflict, ErrorCode::Conflict);
        assert_eq!(
            serde_json::to_value(&already_spent).unwrap(),
            json!("TRANSACTION_INPUT_ALREADY_SPENT")
        );
        assert_eq!(
            serde_json::to_value(&conflict).unwrap(),
            json!("TRANSACTION_CONFLICT")
        );
        // The already-spent detail must not mention the mempool any more.
        let detail = match ApiError::from(&BdkUtilError::TransactionInputAlreadySpentError) {
            ApiError::Specific { detail, .. } => detail.unwrap(),
            other => panic!("unexpected ApiError: {other:?}"),
        };
        assert!(!detail.to_lowercase().contains("mempool"), "{detail}");
    }

    fn connection_refused() -> electrum_client::Error {
        electrum_client::Error::IOError(std::io::Error::new(
            std::io::ErrorKind::ConnectionRefused,
            "connection refused",
        ))
    }

    // --- Regtest bitcoind check -------------------------------------------------------------
    //
    // These tests need the regtest bitcoind from `just sidecars` (REGTEST_BITCOIND_SERVER_URI,
    // default 127.0.0.1:18443) with the funded treasury wallet; `just test` starts it. There is
    // no Electrum server: the closure passed to `broadcast_with` sends the transaction to
    // bitcoind and wraps a bitcoind RPC error in the same Protocol envelope the signet Electrum
    // server returns (see the "signet" cases above).
    //
    // These tests mine blocks, and two of them check what is still in the mempool between two
    // steps, so a block mined in between breaks them. Every test that mines a block or reads the
    // regtest mempool holds `regtest_lock` for its whole run, so they take turns.
    //
    // Run: cargo --locked nextest run -p bdk_utils regtest_

    /// Funds a fresh single-sig wallet from the treasury and confirms the funding transaction.
    fn regtest_funded_wallet() -> (Wallet, OutPoint) {
        let mut wallet = regtest_wallet();
        let address = wallet.reveal_next_address(KeychainKind::External).address;
        let funding_txid = treasury_fund_address(&address, Amount::from_sat(1_000_000));
        let rpc = generate_rpc_client(None);
        let tip = generate_block(1, &fresh_regtest_address()).unwrap()[0];

        let funding_tx = rpc.get_raw_transaction(&funding_txid, None).unwrap();
        let vout = funding_tx
            .output
            .iter()
            .position(|o| o.script_pubkey == address.script_pubkey())
            .unwrap() as u32;
        let height = rpc.get_block_header_info(&tip).unwrap().height as u32;
        insert_checkpoint(&mut wallet, BlockId { height, hash: tip });
        let funding_txout = funding_tx.output[vout as usize].clone();
        insert_tx(&mut wallet, funding_tx);
        let outpoint = OutPoint {
            txid: funding_txid,
            vout,
        };
        wallet.insert_txout(outpoint, funding_txout);
        (wallet, outpoint)
    }

    fn regtest_wallet() -> Wallet {
        let xprv = Xpriv::generate(()).unwrap();
        let external = Bip84(xprv.clone(), KeychainKind::External)
            .build(Network::Regtest)
            .unwrap();
        let internal = Bip84(xprv, KeychainKind::Internal)
            .build(Network::Regtest)
            .unwrap();
        Wallet::create(external, internal)
            .network(Network::Regtest)
            .create_wallet_no_persist()
            .unwrap()
    }

    fn fresh_regtest_address() -> Address {
        regtest_wallet()
            .reveal_next_address(KeychainKind::External)
            .address
    }

    /// Spends `coin` to a fresh address. `rbf` controls whether the input signals replaceability.
    fn regtest_spend(
        wallet: &mut Wallet,
        coin: OutPoint,
        amount_sats: u64,
        sat_per_vb: u64,
        rbf: bool,
    ) -> BitcoinPsbt {
        let mut builder = wallet.build_tx();
        builder
            .add_recipient(
                fresh_regtest_address().script_pubkey(),
                Amount::from_sat(amount_sats),
            )
            .fee_rate(FeeRate::from_sat_per_vb(sat_per_vb).unwrap())
            .nlocktime(LockTime::ZERO)
            .manually_selected_only()
            .add_utxo(coin)
            .unwrap();
        if !rbf {
            builder.set_exact_sequence(Sequence::MAX);
        }
        let mut psbt = builder.finish().unwrap();
        assert!(wallet.sign(&mut psbt, SignOptions::default()).unwrap());
        psbt
    }

    /// Sends to bitcoind and returns a bitcoind RPC error inside the Electrum Protocol envelope.
    fn regtest_send(
        rpc: &Client,
        tx: &Transaction,
    ) -> Result<bdk_wallet::bitcoin::Txid, electrum_client::Error> {
        rpc.send_raw_transaction(tx).map_err(|error| match error {
            bdk_bitcoind_rpc::bitcoincore_rpc::Error::JsonRpc(
                bdk_bitcoind_rpc::bitcoincore_rpc::jsonrpc::error::Error::Rpc(rpc_error),
            ) => electrum_client::Error::Protocol(json!({
                "code": -32603,
                "message": format!(
                    "sendrawtransaction RPC error: {}",
                    json!({"code": rpc_error.code, "message": rpc_error.message})
                ),
            })),
            other => panic!("not a bitcoind RPC error: {other:?}"),
        })
    }

    fn regtest_confirmations(rpc: &Client, txid: &bdk_wallet::bitcoin::Txid) -> u32 {
        rpc.get_raw_transaction_info(txid, None)
            .unwrap()
            .confirmations
            .unwrap_or(0)
    }

    /// Broadcast, broadcast again in the mempool, mine, broadcast again: always Ok.
    #[test]
    fn regtest_rebroadcast_same_transaction_is_success() {
        let _lock = regtest_lock();
        let rpc = generate_rpc_client(None);
        let (mut wallet, coin) = regtest_funded_wallet();
        let mut psbt = regtest_spend(&mut wallet, coin, 50_000, 10, true);
        let tx = psbt.clone().extract_tx().unwrap();
        let txid = tx.compute_txid();

        // Send 1: new transaction.
        broadcast_with(&mut psbt, |tx| regtest_send(&rpc, tx)).expect("send 1");
        // Send 2: same transaction, still in the mempool.
        broadcast_with(&mut psbt, |tx| regtest_send(&rpc, tx)).expect("send 2 (in mempool)");
        assert_eq!(regtest_confirmations(&rpc, &txid), 0);

        generate_block(1, &fresh_regtest_address()).unwrap();
        assert!(regtest_confirmations(&rpc, &txid) >= 1);

        // Send 3: same transaction, now confirmed.
        let raw = regtest_send(&rpc, &tx).unwrap_err();
        assert!(
            already_confirmed_message(&raw).is_some(),
            "bitcoind text is not an already-confirmed text: {raw:?}"
        );
        broadcast_with(&mut psbt, |tx| regtest_send(&rpc, tx)).expect("send 3 (confirmed)");
    }

    /// The coin was spent by a confirmed transaction; a different spend of it is rejected.
    #[test]
    fn regtest_spending_an_already_spent_coin_is_input_already_spent() {
        let _lock = regtest_lock();
        let rpc = generate_rpc_client(None);
        let (mut wallet, coin) = regtest_funded_wallet();
        let mut a = regtest_spend(&mut wallet, coin, 50_000, 10, true);
        let mut b = regtest_spend(&mut wallet, coin, 40_000, 10, true);
        assert_ne!(
            a.unsigned_tx.compute_txid(),
            b.unsigned_tx.compute_txid(),
            "A and B must be different transactions"
        );

        broadcast_with(&mut a, |tx| regtest_send(&rpc, tx)).expect("send A");
        generate_block(1, &fresh_regtest_address()).unwrap();

        let result = broadcast_with(&mut b, |tx| regtest_send(&rpc, tx));
        assert!(
            matches!(result, Err(BdkUtilError::TransactionInputAlreadySpentError)),
            "{result:?}"
        );
    }

    /// Another transaction for the same coin is in the mempool.
    /// `rbf` is whether A allows replacement; bitcoind words the rejection differently.
    #[rstest]
    #[case::replaceable(true)]
    #[case::not_replaceable(false)]
    #[test]
    fn regtest_conflicting_mempool_transaction_is_conflict(#[case] rbf: bool) {
        let _lock = regtest_lock();
        let rpc = generate_rpc_client(None);
        let (mut wallet, coin) = regtest_funded_wallet();
        let mut a = regtest_spend(&mut wallet, coin, 50_000, 10, rbf);
        // Same coin, lower fee rate, different output: no replacement is possible.
        let mut b = regtest_spend(&mut wallet, coin, 40_000, 2, rbf);

        broadcast_with(&mut a, |tx| regtest_send(&rpc, tx)).expect("send A");
        let result = broadcast_with(&mut b, |tx| regtest_send(&rpc, tx));
        assert!(
            matches!(result, Err(BdkUtilError::TransactionConflictError)),
            "{result:?}"
        );
    }
}
