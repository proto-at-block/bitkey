//! W3 batch sweep signing commands.
//!
//! One command wrapper per wire message (`batch_sweep_*_cmd` in wallet.proto).
//! A round signs many single-input, single-output sweep transactions after
//! one on-device approval. The device signs the whole round as soon as the
//! user approves it, the same way the stream-sign path does, so there is no
//! separate sign command:
//!
//! ```text
//! batch_sweep_status_cmd → batch_sweep_status_rsp
//! batch_sweep_start_cmd → SUCCESS
//! batch_sweep_transfer_cmd (×N chunks) → batch_sweep_transfer_rsp
//! batch_sweep_finalize_cmd → CONFIRMATION_PENDING + handles
//! get_confirmation_result_cmd → CONFIRMATION_PENDING (while signing)
//! get_confirmation_result_cmd → batch_sweep_approved
//! batch_sweep_get_signatures_cmd (×pages) → batch_sweep_get_signatures_rsp
//! ```
//!
//! Every wrapper rejects inputs above the nanopb limits with
//! `CommandError::InvalidArguments` before it sends anything.
//!
//! The W3 firmware answers FEATURE_NOT_SUPPORTED to every batch command for
//! now, W1 always does, and firmware older than these messages answers
//! UNKNOWN_MESSAGE. `BatchSweepGetStatus` maps both to
//! `BatchSweepStatus::Unsupported`; the other wrappers return the error.

use next_gen::generator;

use crate::{
    command_interface::command,
    errors::CommandError,
    fwpb::{
        self, wallet_rsp::Msg, BatchSweepFinalizeCmd, BatchSweepGetSignaturesCmd,
        BatchSweepStartCmd, BatchSweepStatusCmd, BatchSweepTransferCmd, BatchSweepTransferRsp,
        Status, WalletRsp,
    },
    wca::decode_and_check,
};

use super::sweep_sign::{validate_xpub, SweepXpub};

/// The batch sweep protocol version this app knows. The device reports its
/// version in `batch_sweep_status_rsp`. A higher version is a protocol this
/// app doesn't know, so `BatchSweepGetStatus` reports it as unsupported.
pub const BATCH_SWEEP_PROTOCOL_VERSION: u32 = 1;
/// Largest `chunk_data` in one transfer. It matches the nanopb `max_size` in
/// wallet.proto, which every chunked command uses (stream transfer, firmware
/// update), so a full chunk plus the `wallet_cmd` wrapper fits in one APDU
/// (`MAX_PROTO_SIZE` in wca.rs, 505 bytes).
pub const BATCH_SWEEP_CHUNK_SIZE: usize = 452;
/// Largest number of signatures in one get-signatures page (nanopb
/// `max_count`). Each `batch_sweep_signature_entry` takes up to 118 bytes in
/// the reply (114 when `tx_index` is below 128), so a full page of 10 is larger
/// than one APDU (`MAX_PROTO_SIZE`, 505 bytes) and needs GET_RESPONSE chaining.
/// Four entries fit in one APDU, the same page size the stream path uses
/// (`SIGNATURE_BATCH_SIZE` in the Android `BitkeyW3Commands`).
pub const BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE: u32 = 10;

const COMMITMENT_HASH_LEN: usize = 32;
/// `batch_sweep_signature_entry.pubkey` (`max_size` 33 in wallet.proto).
const COMPRESSED_PUBKEY_LEN: usize = 33;
/// `batch_sweep_signature_entry.signature` is a DER ECDSA signature plus a
/// sighash type byte. The proto sets `max_size` 73 and names no minimum. The
/// smallest DER signature is 8 bytes (`30 06 02 01 r 02 01 s`), so with the
/// sighash byte the smallest valid field is 9.
const MIN_SIGNATURE_LEN: usize = 9;
const MAX_SIGNATURE_LEN: usize = 73;
const CONFIRMATION_HANDLE_LEN: usize = 32;
const ROUND_HASH_LEN: usize = 32;

/// Result of `batch_sweep_start_cmd`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BatchSweepStartResult {
    Success,
}

/// Result of `batch_sweep_transfer_cmd`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BatchSweepTransferResult {
    /// Chunk stored.
    Success,
    /// The device rejected the whole round because the transaction at
    /// `tx_index` failed its shape check (INVALID_ARGUMENT with
    /// `rejected_tx_index`).
    TransactionRejected { tx_index: u32 },
}

/// Result of `batch_sweep_finalize_cmd`. After the user approves, the
/// `get_confirmation_result_cmd` reply is `batch_sweep_approved`, which
/// `GetConfirmationResult` returns as
/// `ConfirmedCommandResult::BatchSweepApproved`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BatchSweepFinalizeResult {
    ConfirmationPending {
        response_handle: Vec<u8>,
        confirmation_handle: Vec<u8>,
    },
}

/// One signature of a signed round.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BatchSweepSignature {
    /// Zero-based index of the transaction in the round.
    pub tx_index: u32,
    /// Compressed public key that produced the signature (33 bytes).
    pub pubkey: Vec<u8>,
    /// DER-encoded ECDSA signature + sighash type byte (max 73 bytes).
    pub signature: Vec<u8>,
}

/// Progress of the round stored on the device (`batch_sweep_status_rsp`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BatchSweepRoundStatus {
    pub protocol_version: u32,
    pub max_transactions: u32,
    pub batch_stored: bool,
    pub num_transactions: u32,
    pub next_sequence_id: u32,
    pub approved: bool,
    pub approval_ms_remaining: u32,
    pub num_signed: u32,
    /// SHA256 of the stored round payload; empty when no round is stored.
    pub round_hash: Vec<u8>,
}

/// Result of `batch_sweep_status_cmd`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BatchSweepStatus {
    /// The firmware cannot run a batch round this app knows: it does not know
    /// the command (UNKNOWN_MESSAGE), answers FEATURE_NOT_SUPPORTED, or reports
    /// a protocol version this app does not know.
    Unsupported,
    /// The firmware runs protocol version `BATCH_SWEEP_PROTOCOL_VERSION`.
    Supported { status: BatchSweepRoundStatus },
}

// ============================================================================
// batch_sweep_start
// ============================================================================

#[generator(yield(Vec<u8>), resume(Vec<u8>))]
fn batch_sweep_start(
    old_account_index: u32,
    app_xpub: SweepXpub,
    server_xpub: SweepXpub,
    num_transactions: u32,
    payload_size: u32,
    btc_display_unit: fwpb::BtcDisplayUnit,
) -> Result<BatchSweepStartResult, CommandError> {
    validate_xpub(&app_xpub)?;
    validate_xpub(&server_xpub)?;
    if num_transactions == 0 {
        return Err(CommandError::InvalidArguments);
    }

    let apdu: apdu::Command = BatchSweepStartCmd {
        sweep_app_xpub_pubkey: app_xpub.pubkey,
        sweep_app_xpub_chaincode: app_xpub.chaincode,
        sweep_server_xpub_pubkey: server_xpub.pubkey,
        sweep_server_xpub_chaincode: server_xpub.chaincode,
        old_account_index,
        num_transactions,
        payload_size,
        btc_display_unit: btc_display_unit.into(),
    }
    .try_into()?;

    let data = yield_!(apdu.into());
    let wallet_rsp = decode_and_check(apdu::Response::from(data))?;
    expect_status_only(&wallet_rsp)?;
    Ok(BatchSweepStartResult::Success)
}

command!(BatchSweepStart = batch_sweep_start -> BatchSweepStartResult,
    old_account_index: u32,
    app_xpub: SweepXpub,
    server_xpub: SweepXpub,
    num_transactions: u32,
    payload_size: u32,
    btc_display_unit: fwpb::BtcDisplayUnit
);

// ============================================================================
// batch_sweep_transfer
// ============================================================================

#[generator(yield(Vec<u8>), resume(Vec<u8>))]
fn batch_sweep_transfer(
    sequence_id: u32,
    chunk_data: Vec<u8>,
) -> Result<BatchSweepTransferResult, CommandError> {
    if chunk_data.is_empty() || chunk_data.len() > BATCH_SWEEP_CHUNK_SIZE {
        return Err(CommandError::InvalidArguments);
    }

    let apdu: apdu::Command = BatchSweepTransferCmd {
        sequence_id,
        chunk_data,
    }
    .try_into()?;

    let data = yield_!(apdu.into());
    if let Some(tx_index) = rejected_tx_index(&data) {
        return Ok(BatchSweepTransferResult::TransactionRejected { tx_index });
    }

    let wallet_rsp = decode_and_check(apdu::Response::from(data))?;
    if Status::try_from(wallet_rsp.status) != Ok(Status::Success) {
        return Err(CommandError::InvalidResponse);
    }
    match wallet_rsp.msg {
        Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp {
            has_rejected_tx_index: false,
            ..
        })) => Ok(BatchSweepTransferResult::Success),
        Some(Msg::BatchSweepTransferRsp(_)) => Err(CommandError::InvalidResponse),
        _ => Err(CommandError::MissingMessage),
    }
}

/// The rejected transaction index of an INVALID_ARGUMENT transfer reply, if
/// the reply names one. `decode_and_check` turns INVALID_ARGUMENT into an
/// error and drops the message, so read it first.
fn rejected_tx_index(data: &[u8]) -> Option<u32> {
    use prost::Message;

    let response = apdu::Response::from(data.to_vec());
    let wallet_rsp = WalletRsp::decode(response.data.as_slice()).ok()?;
    if Status::try_from(wallet_rsp.status) != Ok(Status::InvalidArgument) {
        return None;
    }
    match wallet_rsp.msg {
        Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp {
            has_rejected_tx_index: true,
            rejected_tx_index,
        })) => Some(rejected_tx_index),
        _ => None,
    }
}

command!(BatchSweepTransfer = batch_sweep_transfer -> BatchSweepTransferResult,
    sequence_id: u32,
    chunk_data: Vec<u8>
);

// ============================================================================
// batch_sweep_finalize
// ============================================================================

#[generator(yield(Vec<u8>), resume(Vec<u8>))]
fn batch_sweep_finalize(
    commitment_hash: Vec<u8>,
) -> Result<BatchSweepFinalizeResult, CommandError> {
    if commitment_hash.len() != COMMITMENT_HASH_LEN {
        return Err(CommandError::InvalidArguments);
    }

    let apdu: apdu::Command = BatchSweepFinalizeCmd { commitment_hash }.try_into()?;

    let data = yield_!(apdu.into());
    let wallet_rsp = decode_and_check(apdu::Response::from(data))?;
    if Status::try_from(wallet_rsp.status) != Ok(Status::ConfirmationPending)
        || wallet_rsp.msg.is_some()
        || wallet_rsp.response_handle.len() != CONFIRMATION_HANDLE_LEN
        || wallet_rsp.confirmation_handle.len() != CONFIRMATION_HANDLE_LEN
    {
        return Err(CommandError::InvalidResponse);
    }
    Ok(BatchSweepFinalizeResult::ConfirmationPending {
        response_handle: wallet_rsp.response_handle,
        confirmation_handle: wallet_rsp.confirmation_handle,
    })
}

command!(BatchSweepFinalize = batch_sweep_finalize -> BatchSweepFinalizeResult,
    commitment_hash: Vec<u8>
);

// ============================================================================
// batch_sweep_get_signatures
// ============================================================================

#[generator(yield(Vec<u8>), resume(Vec<u8>))]
fn batch_sweep_get_signatures(
    start_index: u32,
    count: u32,
) -> Result<Vec<BatchSweepSignature>, CommandError> {
    if count == 0 || count > BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE {
        return Err(CommandError::InvalidArguments);
    }

    let apdu: apdu::Command = BatchSweepGetSignaturesCmd { start_index, count }.try_into()?;

    let data = yield_!(apdu.into());
    let wallet_rsp = decode_and_check(apdu::Response::from(data))?;
    if Status::try_from(wallet_rsp.status) != Ok(Status::Success) {
        return Err(CommandError::InvalidResponse);
    }
    let Some(Msg::BatchSweepGetSignaturesRsp(rsp)) = wallet_rsp.msg else {
        return Err(CommandError::MissingMessage);
    };

    // The page must be exactly the indexes the request named, in order. The
    // proto lets the last page be shorter than `count` (the round holds
    // `num_transactions` signatures), so a short page is a contiguous prefix
    // starting at `start_index`. It is never empty: the request asked for at
    // least one signature, and a caller that pages until it sees a short or
    // empty page would take an empty page in the middle of a round for the end
    // of the round. Indexes are compared as u64 so a page at the top of the
    // u32 range cannot wrap around.
    if rsp.signatures.is_empty() || rsp.signatures.len() > count as usize {
        return Err(CommandError::InvalidResponse);
    }
    for (offset, entry) in rsp.signatures.iter().enumerate() {
        if u64::from(entry.tx_index) != u64::from(start_index) + offset as u64
            || !is_compressed_pubkey(&entry.pubkey)
            || !(MIN_SIGNATURE_LEN..=MAX_SIGNATURE_LEN).contains(&entry.signature.len())
        {
            return Err(CommandError::InvalidResponse);
        }
    }

    Ok(rsp
        .signatures
        .into_iter()
        .map(|entry| BatchSweepSignature {
            tx_index: entry.tx_index,
            pubkey: entry.pubkey,
            signature: entry.signature,
        })
        .collect())
}

/// A compressed secp256k1 public key: 33 bytes with a 0x02 or 0x03 prefix.
/// This only checks the shape, not that the bytes are a point on the curve.
fn is_compressed_pubkey(pubkey: &[u8]) -> bool {
    pubkey.len() == COMPRESSED_PUBKEY_LEN && matches!(pubkey[0], 0x02 | 0x03)
}

command!(BatchSweepGetSignatures = batch_sweep_get_signatures -> Vec<BatchSweepSignature>,
    start_index: u32,
    count: u32
);

// ============================================================================
// batch_sweep_status
// ============================================================================

#[generator(yield(Vec<u8>), resume(Vec<u8>))]
fn batch_sweep_get_status() -> Result<BatchSweepStatus, CommandError> {
    let apdu: apdu::Command = BatchSweepStatusCmd {}.try_into()?;

    let data = yield_!(apdu.into());
    let wallet_rsp = match decode_and_check(apdu::Response::from(data)) {
        Ok(wallet_rsp) => wallet_rsp,
        // Firmware without the batch commands. Only these two statuses mean
        // that: a locked device answers UNAUTHENTICATED before the firmware
        // looks at the command, so that and every other error stays an error.
        Err(CommandError::UnknownMessage) | Err(CommandError::FeatureNotSupported) => {
            return Ok(BatchSweepStatus::Unsupported)
        }
        Err(error) => return Err(error),
    };
    if Status::try_from(wallet_rsp.status) != Ok(Status::Success) {
        return Err(CommandError::InvalidResponse);
    }
    let Some(Msg::BatchSweepStatusRsp(rsp)) = wallet_rsp.msg else {
        return Err(CommandError::MissingMessage);
    };

    match rsp.protocol_version {
        BATCH_SWEEP_PROTOCOL_VERSION => {}
        // A newer protocol this app does not know: use today's sweep command.
        version if version > BATCH_SWEEP_PROTOCOL_VERSION => {
            return Ok(BatchSweepStatus::Unsupported)
        }
        // Version 0 means the field is missing.
        _ => return Err(CommandError::InvalidResponse),
    }
    if !rsp.round_hash.is_empty() && rsp.round_hash.len() != ROUND_HASH_LEN {
        return Err(CommandError::InvalidResponse);
    }

    Ok(BatchSweepStatus::Supported {
        status: BatchSweepRoundStatus {
            protocol_version: rsp.protocol_version,
            max_transactions: rsp.max_transactions,
            batch_stored: rsp.batch_stored,
            num_transactions: rsp.num_transactions,
            next_sequence_id: rsp.next_sequence_id,
            approved: rsp.approved,
            approval_ms_remaining: rsp.approval_ms_remaining,
            num_signed: rsp.num_signed,
            round_hash: rsp.round_hash,
        },
    })
}

command!(BatchSweepGetStatus = batch_sweep_get_status -> BatchSweepStatus);

/// Start replies with the global status only: SUCCESS and no message.
fn expect_status_only(wallet_rsp: &WalletRsp) -> Result<(), CommandError> {
    if Status::try_from(wallet_rsp.status) != Ok(Status::Success) || wallet_rsp.msg.is_some() {
        return Err(CommandError::InvalidResponse);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use prost::Message;

    use super::*;
    use crate::{
        command_interface::{Command, State},
        fwpb::{
            wallet_cmd, BatchSweepGetSignaturesRsp, BatchSweepSignatureEntry, BatchSweepStatusRsp,
            BtcDisplayUnit, SignStreamTransferRsp, SweepSignRsp, WalletCmd,
        },
    };

    // ------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------

    /// Takes the first APDU a command yields and decodes its payload as the
    /// WalletCmd the firmware will see.
    fn sent_cmd<T: std::fmt::Debug>(command: &impl Command<T, CommandError>) -> wallet_cmd::Msg {
        let State::Data { response: apdu } = command.next(vec![]).expect("first APDU") else {
            panic!("expected an APDU");
        };
        assert_eq!(&apdu[..2], &[0x87, 0x75], "WCA proto command");
        // Short Lc (1 byte) or extended Lc (0x00 + 2 bytes), see apdu::Command::serialize.
        let (lc, payload) = if apdu[4] == 0 {
            (u16::from_be_bytes([apdu[5], apdu[6]]) as usize, &apdu[7..])
        } else {
            (apdu[4] as usize, &apdu[5..])
        };
        assert_eq!(lc, payload.len());
        assert_eq!(
            u16::from_be_bytes([apdu[2], apdu[3]]) as usize,
            payload.len(),
            "P1/P2 carry the proto size"
        );
        WalletCmd::decode(payload)
            .expect("payload decodes as WalletCmd")
            .msg
            .expect("oneof set")
    }

    fn reply(wallet_rsp: WalletRsp) -> Vec<u8> {
        let mut bytes = wallet_rsp.encode_to_vec();
        bytes.extend_from_slice(&[0x90, 0x00]);
        bytes
    }

    fn status_reply(status: Status, msg: Option<Msg>) -> Vec<u8> {
        reply(WalletRsp {
            status: status.into(),
            msg,
            ..Default::default()
        })
    }

    /// Error statuses from wallet.proto's batch sweep section, plus the ones
    /// every command can get, with the error each maps to.
    fn error_statuses() -> Vec<(Status, fn(&CommandError) -> bool)> {
        vec![
            (Status::InvalidState, |e| {
                matches!(e, CommandError::InvalidState)
            }),
            (Status::InvalidArgument, |e| {
                matches!(e, CommandError::InvalidArguments)
            }),
            (Status::ConfirmationMismatch, |e| {
                matches!(e, CommandError::ConfirmationMismatch)
            }),
            (Status::ConfirmationNotCompleted, |e| {
                matches!(e, CommandError::ConfirmationNotCompleted)
            }),
            (Status::FeatureNotSupported, |e| {
                matches!(e, CommandError::FeatureNotSupported)
            }),
            (Status::UnknownMessage, |e| {
                matches!(e, CommandError::UnknownMessage)
            }),
            (Status::Unauthenticated, |e| {
                matches!(e, CommandError::Unauthenticated)
            }),
            (Status::Error, |e| {
                matches!(e, CommandError::GeneralCommandError)
            }),
        ]
    }

    fn app_xpub() -> SweepXpub {
        SweepXpub {
            pubkey: [vec![0x02], vec![0xa1; 32]].concat(),
            chaincode: vec![0xa2; 32],
        }
    }

    fn server_xpub() -> SweepXpub {
        SweepXpub {
            pubkey: [vec![0x03], vec![0xb1; 32]].concat(),
            chaincode: vec![0xb2; 32],
        }
    }

    fn start() -> BatchSweepStart {
        BatchSweepStart::new(
            3,
            app_xpub(),
            server_xpub(),
            257,
            257 * 151,
            BtcDisplayUnit::Bitcoin,
        )
    }

    fn full_chunk() -> Vec<u8> {
        (0..BATCH_SWEEP_CHUNK_SIZE).map(|i| i as u8).collect()
    }

    fn handle(byte: u8) -> Vec<u8> {
        vec![byte; CONFIRMATION_HANDLE_LEN]
    }

    fn round_status() -> BatchSweepStatusRsp {
        BatchSweepStatusRsp {
            protocol_version: BATCH_SWEEP_PROTOCOL_VERSION,
            max_transactions: 500,
            batch_stored: true,
            num_transactions: 257,
            next_sequence_id: 86,
            approved: true,
            approval_ms_remaining: 42_000,
            num_signed: 12,
            round_hash: vec![0xcd; ROUND_HASH_LEN],
        }
    }

    // ------------------------------------------------------------------------
    // Bytes sent
    // ------------------------------------------------------------------------

    #[test]
    fn start_sends_every_field() {
        let wallet_cmd::Msg::BatchSweepStartCmd(cmd) = sent_cmd(&start()) else {
            panic!("wrong command variant");
        };
        assert_eq!(
            cmd,
            BatchSweepStartCmd {
                sweep_app_xpub_pubkey: app_xpub().pubkey,
                sweep_app_xpub_chaincode: app_xpub().chaincode,
                sweep_server_xpub_pubkey: server_xpub().pubkey,
                sweep_server_xpub_chaincode: server_xpub().chaincode,
                old_account_index: 3,
                num_transactions: 257,
                payload_size: 257 * 151,
                btc_display_unit: BtcDisplayUnit::Bitcoin.into(),
            }
        );
    }

    #[test]
    fn transfer_sends_every_field() {
        let wallet_cmd::Msg::BatchSweepTransferCmd(cmd) =
            sent_cmd(&BatchSweepTransfer::new(9, full_chunk()))
        else {
            panic!("wrong command variant");
        };
        assert_eq!(cmd.sequence_id, 9);
        assert_eq!(cmd.chunk_data, full_chunk());
    }

    #[test]
    fn finalize_sends_every_field() {
        let hash: Vec<u8> = (0..32).collect();
        let wallet_cmd::Msg::BatchSweepFinalizeCmd(cmd) =
            sent_cmd(&BatchSweepFinalize::new(hash.clone()))
        else {
            panic!("wrong command variant");
        };
        assert_eq!(cmd.commitment_hash, hash);
    }

    #[test]
    fn get_signatures_sends_every_field() {
        let wallet_cmd::Msg::BatchSweepGetSignaturesCmd(cmd) =
            sent_cmd(&BatchSweepGetSignatures::new(40, 7))
        else {
            panic!("wrong command variant");
        };
        assert_eq!(cmd.start_index, 40);
        assert_eq!(cmd.count, 7);
    }

    #[test]
    fn status_sends_status_command() {
        let msg = sent_cmd(&BatchSweepGetStatus::new());
        assert_eq!(
            msg,
            wallet_cmd::Msg::BatchSweepStatusCmd(BatchSweepStatusCmd {})
        );
    }

    #[test]
    fn largest_inputs_fit_one_apdu() {
        let wallet_cmd::Msg::BatchSweepTransferCmd(cmd) =
            sent_cmd(&BatchSweepTransfer::new(u32::MAX, full_chunk()))
        else {
            panic!("wrong command variant");
        };
        assert_eq!(cmd.chunk_data.len(), BATCH_SWEEP_CHUNK_SIZE);
        let wallet_cmd::Msg::BatchSweepGetSignaturesCmd(cmd) = sent_cmd(
            &BatchSweepGetSignatures::new(u32::MAX - 9, BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE),
        ) else {
            panic!("wrong command variant");
        };
        assert_eq!(cmd.count, BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE);
    }

    // ------------------------------------------------------------------------
    // Limits: rejected before any APDU is sent
    // ------------------------------------------------------------------------

    fn rejected_before_sending<T: std::fmt::Debug>(command: impl Command<T, CommandError>) {
        assert!(matches!(
            command.next(vec![]),
            Err(CommandError::InvalidArguments)
        ));
    }

    #[test]
    fn start_rejects_bad_inputs() {
        let short_pubkey = SweepXpub {
            pubkey: vec![0x02; 32],
            chaincode: vec![0xa2; 32],
        };
        let long_chaincode = SweepXpub {
            pubkey: vec![0x03; 33],
            chaincode: vec![0xb2; 33],
        };
        rejected_before_sending(BatchSweepStart::new(
            3,
            short_pubkey,
            server_xpub(),
            1,
            151,
            BtcDisplayUnit::Satoshi,
        ));
        rejected_before_sending(BatchSweepStart::new(
            3,
            app_xpub(),
            long_chaincode,
            1,
            151,
            BtcDisplayUnit::Satoshi,
        ));
        rejected_before_sending(BatchSweepStart::new(
            3,
            app_xpub(),
            server_xpub(),
            0,
            0,
            BtcDisplayUnit::Satoshi,
        ));
    }

    #[test]
    fn transfer_rejects_bad_chunks() {
        rejected_before_sending(BatchSweepTransfer::new(
            0,
            vec![0; BATCH_SWEEP_CHUNK_SIZE + 1],
        ));
        rejected_before_sending(BatchSweepTransfer::new(0, vec![]));
    }

    #[test]
    fn finalize_rejects_bad_hash() {
        rejected_before_sending(BatchSweepFinalize::new(vec![0; 31]));
        rejected_before_sending(BatchSweepFinalize::new(vec![0; 33]));
    }

    #[test]
    fn get_signatures_rejects_bad_count() {
        rejected_before_sending(BatchSweepGetSignatures::new(
            0,
            BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE + 1,
        ));
        rejected_before_sending(BatchSweepGetSignatures::new(0, 0));
    }

    // ------------------------------------------------------------------------
    // Reply mapping
    // ------------------------------------------------------------------------

    /// Sends the command, feeds it `response`, and returns the result.
    fn run<T: std::fmt::Debug>(
        command: impl Command<T, CommandError>,
        response: Vec<u8>,
    ) -> Result<T, CommandError> {
        command.next(vec![]).expect("first APDU");
        match command.next(response)? {
            State::Result { value } => Ok(value),
            State::Data { response } => panic!("unexpected second APDU: {response:?}"),
        }
    }

    fn wrong_variant() -> Option<Msg> {
        Some(Msg::SignStreamTransferRsp(SignStreamTransferRsp {}))
    }

    #[test]
    fn start_replies() {
        assert_eq!(
            run(start(), status_reply(Status::Success, None)).unwrap(),
            BatchSweepStartResult::Success
        );
        for (status, is_expected) in error_statuses() {
            let error = run(start(), status_reply(status, None)).unwrap_err();
            assert!(is_expected(&error), "{status:?} gave {error:?}");
        }
        assert!(matches!(
            run(start(), status_reply(Status::Success, wrong_variant())),
            Err(CommandError::InvalidResponse)
        ));
        assert!(matches!(
            run(start(), status_reply(Status::Unspecified, None)),
            Err(CommandError::InvalidResponse)
        ));
    }

    #[test]
    fn transfer_replies() {
        let transfer = || BatchSweepTransfer::new(9, full_chunk());
        let ok = || {
            Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp {
                has_rejected_tx_index: false,
                rejected_tx_index: 0,
            }))
        };
        assert_eq!(
            run(transfer(), status_reply(Status::Success, ok())).unwrap(),
            BatchSweepTransferResult::Success
        );

        // A bad transaction: INVALID_ARGUMENT naming the transaction.
        let rejected = Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp {
            has_rejected_tx_index: true,
            rejected_tx_index: 117,
        }));
        assert_eq!(
            run(transfer(), status_reply(Status::InvalidArgument, rejected)).unwrap(),
            BatchSweepTransferResult::TransactionRejected { tx_index: 117 }
        );
        // Index 0 is a real transaction.
        let rejected_first = Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp {
            has_rejected_tx_index: true,
            rejected_tx_index: 0,
        }));
        assert_eq!(
            run(
                transfer(),
                status_reply(Status::InvalidArgument, rejected_first)
            )
            .unwrap(),
            BatchSweepTransferResult::TransactionRejected { tx_index: 0 }
        );

        // Every error status without a rejected index is an error, including
        // INVALID_ARGUMENT (for example too many transactions).
        for (status, is_expected) in error_statuses() {
            let error = run(transfer(), status_reply(status, ok())).unwrap_err();
            assert!(is_expected(&error), "{status:?} gave {error:?}");
        }
        // A rejected index only counts with INVALID_ARGUMENT.
        let rejected_on_success = Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp {
            has_rejected_tx_index: true,
            rejected_tx_index: 4,
        }));
        assert!(matches!(
            run(
                transfer(),
                status_reply(Status::Success, rejected_on_success)
            ),
            Err(CommandError::InvalidResponse)
        ));
        let rejected_on_state = Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp {
            has_rejected_tx_index: true,
            rejected_tx_index: 4,
        }));
        assert!(matches!(
            run(
                transfer(),
                status_reply(Status::InvalidState, rejected_on_state)
            ),
            Err(CommandError::InvalidState)
        ));
        assert!(matches!(
            run(transfer(), status_reply(Status::Success, wrong_variant())),
            Err(CommandError::MissingMessage)
        ));
        assert!(matches!(
            run(transfer(), status_reply(Status::Success, None)),
            Err(CommandError::MissingMessage)
        ));
    }

    #[test]
    fn finalize_replies() {
        let finalize = || BatchSweepFinalize::new(vec![0x5a; 32]);
        let pending = |response_handle, confirmation_handle, msg| {
            reply(WalletRsp {
                status: Status::ConfirmationPending.into(),
                response_handle,
                confirmation_handle,
                msg,
                ..Default::default()
            })
        };
        assert_eq!(
            run(finalize(), pending(handle(1), handle(2), None)).unwrap(),
            BatchSweepFinalizeResult::ConfirmationPending {
                response_handle: handle(1),
                confirmation_handle: handle(2),
            }
        );
        for (status, is_expected) in error_statuses() {
            let error = run(finalize(), status_reply(status, None)).unwrap_err();
            assert!(is_expected(&error), "{status:?} gave {error:?}");
        }
        for response in [
            status_reply(Status::Success, None),
            pending(vec![], handle(2), None),
            pending(handle(1), vec![2; 31], None),
            pending(handle(1), handle(2), wrong_variant()),
        ] {
            assert!(matches!(
                run(finalize(), response),
                Err(CommandError::InvalidResponse)
            ));
        }
    }

    /// A well-formed signature entry: a 33-byte compressed pubkey and a
    /// 71-byte DER-like signature with a sighash byte.
    fn signature_entry(tx_index: u32) -> BatchSweepSignatureEntry {
        let mut signature = vec![0x30, 0x44];
        signature.resize(70, tx_index as u8);
        signature.push(0x01);
        let mut pubkey = vec![0x02];
        pubkey.resize(33, tx_index as u8);
        BatchSweepSignatureEntry {
            tx_index,
            pubkey,
            signature,
        }
    }

    fn signature_page(entries: Vec<BatchSweepSignatureEntry>) -> Option<Msg> {
        Some(Msg::BatchSweepGetSignaturesRsp(
            BatchSweepGetSignaturesRsp {
                signatures: entries,
            },
        ))
    }

    /// Asks for `count` signatures from `start_index` and feeds the command a
    /// successful reply carrying `entries`.
    fn get_signatures_with(
        start_index: u32,
        count: u32,
        entries: Vec<BatchSweepSignatureEntry>,
    ) -> Result<Vec<BatchSweepSignature>, CommandError> {
        run(
            BatchSweepGetSignatures::new(start_index, count),
            status_reply(Status::Success, signature_page(entries)),
        )
    }

    fn assert_invalid_page(
        start_index: u32,
        count: u32,
        entries: Vec<BatchSweepSignatureEntry>,
        why: &str,
    ) {
        let result = get_signatures_with(start_index, count, entries);
        assert!(
            matches!(result, Err(CommandError::InvalidResponse)),
            "{why}: expected InvalidResponse, got {result:?}"
        );
    }

    #[test]
    fn get_signatures_replies() {
        let get = || BatchSweepGetSignatures::new(40, 3);
        let expected = |tx_index: u32| {
            let entry = signature_entry(tx_index);
            BatchSweepSignature {
                tx_index,
                pubkey: entry.pubkey,
                signature: entry.signature,
            }
        };

        assert_eq!(
            get_signatures_with(
                40,
                3,
                vec![
                    signature_entry(40),
                    signature_entry(41),
                    signature_entry(42)
                ]
            )
            .unwrap(),
            vec![expected(40), expected(41), expected(42)]
        );
        // Fewer at the end of the round: a contiguous prefix is fine.
        assert_eq!(
            get_signatures_with(40, 3, vec![signature_entry(40), signature_entry(41)]).unwrap(),
            vec![expected(40), expected(41)]
        );
        assert_eq!(
            get_signatures_with(40, 3, vec![signature_entry(40)]).unwrap(),
            vec![expected(40)]
        );

        for (status, is_expected) in error_statuses() {
            let error = run(get(), status_reply(status, signature_page(vec![]))).unwrap_err();
            assert!(is_expected(&error), "{status:?} gave {error:?}");
        }
        assert!(matches!(
            run(get(), status_reply(Status::Success, wrong_variant())),
            Err(CommandError::MissingMessage)
        ));
    }

    #[test]
    fn get_signatures_rejects_too_many_entries() {
        // Four entries for a request of three, even though they are contiguous.
        assert_invalid_page(
            40,
            3,
            (40..44).map(signature_entry).collect(),
            "more entries than asked for",
        );
    }

    #[test]
    fn get_signatures_rejects_duplicates() {
        // Each page is no longer than `count`, so only the duplicate is wrong.
        assert_invalid_page(
            40,
            3,
            vec![
                signature_entry(40),
                signature_entry(40),
                signature_entry(40),
            ],
            "the same index three times",
        );
        assert_invalid_page(
            40,
            3,
            vec![
                signature_entry(40),
                signature_entry(41),
                signature_entry(41),
            ],
            "last index repeated",
        );
        assert_invalid_page(
            40,
            3,
            vec![signature_entry(40), signature_entry(40)],
            "first index repeated",
        );
    }

    #[test]
    fn get_signatures_rejects_reordered_entries() {
        assert_invalid_page(
            40,
            3,
            vec![
                signature_entry(41),
                signature_entry(40),
                signature_entry(42),
            ],
            "first two swapped",
        );
        assert_invalid_page(
            40,
            3,
            vec![
                signature_entry(42),
                signature_entry(41),
                signature_entry(40),
            ],
            "descending",
        );
    }

    #[test]
    fn get_signatures_rejects_gaps() {
        assert_invalid_page(
            40,
            3,
            vec![signature_entry(40), signature_entry(42)],
            "41 missing",
        );
        assert_invalid_page(
            40,
            3,
            vec![
                signature_entry(40),
                signature_entry(41),
                signature_entry(43),
            ],
            "42 missing",
        );
        // Reordered with a gap: the shape from the review repro.
        assert_invalid_page(
            40,
            3,
            vec![signature_entry(42), signature_entry(40)],
            "reordered, 41 missing",
        );
    }

    #[test]
    fn get_signatures_rejects_empty_page() {
        // An empty page in the middle of a round must not look like the end of
        // the round: the device answers an error for an index past the end.
        assert_invalid_page(40, 3, vec![], "empty page");
        assert_invalid_page(0, 1, vec![], "empty page for a single signature");
    }

    #[test]
    fn get_signatures_rejects_wrong_start_index() {
        assert_invalid_page(
            40,
            3,
            vec![
                signature_entry(41),
                signature_entry(42),
                signature_entry(43),
            ],
            "starts one late",
        );
        assert_invalid_page(
            40,
            3,
            vec![
                signature_entry(39),
                signature_entry(40),
                signature_entry(41),
            ],
            "starts one early",
        );
        assert_invalid_page(
            40,
            3,
            vec![signature_entry(41), signature_entry(42)],
            "starts one late and is shorter than asked for",
        );
        assert_invalid_page(
            40,
            3,
            vec![signature_entry(41)],
            "only a later index in range",
        );
        assert_invalid_page(40, 3, vec![signature_entry(39)], "only an earlier index");
        assert_invalid_page(40, 3, vec![signature_entry(43)], "only a later index");
        assert_invalid_page(40, 3, vec![signature_entry(0)], "restarts at zero");
    }

    #[test]
    fn get_signatures_index_does_not_wrap_at_u32_max() {
        let start = u32::MAX - 1;
        assert_eq!(
            get_signatures_with(
                start,
                3,
                vec![signature_entry(start), signature_entry(u32::MAX)]
            )
            .unwrap()
            .len(),
            2
        );
        // The index after u32::MAX is not 0.
        assert_invalid_page(
            start,
            3,
            vec![
                signature_entry(start),
                signature_entry(u32::MAX),
                signature_entry(0),
            ],
            "index wrapped to zero",
        );
    }

    #[test]
    fn get_signatures_rejects_wrong_size_pubkeys() {
        let with_pubkey = |pubkey: Vec<u8>| {
            let mut entry = signature_entry(40);
            entry.pubkey = pubkey;
            vec![entry]
        };
        for (pubkey, why) in [
            (vec![], "empty pubkey"),
            (vec![0x02; 32], "short pubkey"),
            (vec![0x02; 34], "long pubkey"),
            (vec![0x02; 4096], "oversized pubkey"),
        ] {
            assert_invalid_page(40, 3, with_pubkey(pubkey), why);
        }
        // Right length, but not a compressed point prefix.
        for prefix in [0x00, 0x01, 0x04, 0xff] {
            let mut pubkey = vec![prefix];
            pubkey.resize(33, 0x11);
            assert_invalid_page(40, 3, with_pubkey(pubkey), "bad compressed prefix");
        }
        // A bad entry later in the page also rejects the page.
        let mut bad = signature_entry(41);
        bad.pubkey = vec![0x02; 32];
        assert_invalid_page(40, 3, vec![signature_entry(40), bad], "bad second entry");
    }

    #[test]
    fn get_signatures_rejects_wrong_size_signatures() {
        let with_signature = |signature: Vec<u8>| {
            let mut entry = signature_entry(40);
            entry.signature = signature;
            vec![entry]
        };
        for (signature, why) in [
            (vec![], "empty signature"),
            (vec![0x30; 8], "short signature"),
            (vec![0x30; 74], "long signature"),
            (vec![0x30; 4096], "oversized signature"),
        ] {
            assert_invalid_page(40, 3, with_signature(signature), why);
        }
        let mut bad = signature_entry(41);
        bad.signature = vec![0x30; 74];
        assert_invalid_page(40, 3, vec![signature_entry(40), bad], "bad second entry");
    }

    #[test]
    fn get_signatures_accepts_signature_size_bounds() {
        for len in [9, 73] {
            let mut entry = signature_entry(40);
            entry.signature = vec![0x30; len];
            let page = get_signatures_with(40, 3, vec![entry]).unwrap();
            assert_eq!(page[0].signature.len(), len);
        }
    }

    #[test]
    fn get_signatures_accepts_a_full_page() {
        let count = BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE;
        let page = get_signatures_with(
            200,
            count,
            (200..200 + count).map(signature_entry).collect(),
        )
        .unwrap();
        assert_eq!(
            page.iter().map(|entry| entry.tx_index).collect::<Vec<_>>(),
            (200..200 + count).collect::<Vec<_>>()
        );
    }

    // ------------------------------------------------------------------------
    // Status: the Unsupported mapping
    // ------------------------------------------------------------------------

    fn status_of(response: Vec<u8>) -> Result<BatchSweepStatus, CommandError> {
        run(BatchSweepGetStatus::new(), response)
    }

    #[test]
    fn status_supported() {
        let rsp = round_status();
        assert_eq!(
            status_of(status_reply(
                Status::Success,
                Some(Msg::BatchSweepStatusRsp(rsp))
            ))
            .unwrap(),
            BatchSweepStatus::Supported {
                status: BatchSweepRoundStatus {
                    protocol_version: 1,
                    max_transactions: 500,
                    batch_stored: true,
                    num_transactions: 257,
                    next_sequence_id: 86,
                    approved: true,
                    approval_ms_remaining: 42_000,
                    num_signed: 12,
                    round_hash: vec![0xcd; 32],
                },
            }
        );
        // No stored round: empty hash.
        let empty = BatchSweepStatusRsp {
            protocol_version: 1,
            max_transactions: 500,
            ..Default::default()
        };
        assert!(matches!(
            status_of(status_reply(
                Status::Success,
                Some(Msg::BatchSweepStatusRsp(empty))
            )),
            Ok(BatchSweepStatus::Supported { .. })
        ));
    }

    #[test]
    fn status_unknown_message_is_unsupported() {
        assert_eq!(
            status_of(status_reply(Status::UnknownMessage, None)).unwrap(),
            BatchSweepStatus::Unsupported
        );
    }

    #[test]
    fn status_feature_not_supported_is_unsupported() {
        assert_eq!(
            status_of(status_reply(
                Status::FeatureNotSupported,
                Some(Msg::BatchSweepStatusRsp(BatchSweepStatusRsp::default()))
            ))
            .unwrap(),
            BatchSweepStatus::Unsupported
        );
    }

    #[test]
    fn status_unauthenticated_is_an_error() {
        // Firmware checks auth before it looks up the tag, so a locked old
        // device also answers UNAUTHENTICATED. It must not read as Unsupported.
        assert!(matches!(
            status_of(status_reply(Status::Unauthenticated, None)),
            Err(CommandError::Unauthenticated)
        ));
    }

    #[test]
    fn status_other_errors_are_errors() {
        for (status, is_expected) in error_statuses() {
            if matches!(status, Status::UnknownMessage | Status::FeatureNotSupported) {
                continue;
            }
            let error = status_of(status_reply(status, None)).unwrap_err();
            assert!(is_expected(&error), "{status:?} gave {error:?}");
        }
    }

    #[test]
    fn status_undecodable_reply_is_an_error() {
        assert!(matches!(
            status_of(vec![0xff, 0xff, 0xff, 0x90, 0x00]),
            Err(CommandError::CorruptResponseEnvelope(_))
        ));
    }

    #[test]
    fn status_unknown_higher_version_is_unsupported() {
        let newer = BatchSweepStatusRsp {
            protocol_version: BATCH_SWEEP_PROTOCOL_VERSION + 1,
            ..round_status()
        };
        assert_eq!(
            status_of(status_reply(
                Status::Success,
                Some(Msg::BatchSweepStatusRsp(newer))
            ))
            .unwrap(),
            BatchSweepStatus::Unsupported
        );
    }

    #[test]
    fn status_malformed_success_is_an_error() {
        let no_version = BatchSweepStatusRsp {
            protocol_version: 0,
            ..round_status()
        };
        let bad_hash = BatchSweepStatusRsp {
            round_hash: vec![0xcd; 31],
            ..round_status()
        };
        for response in [
            status_reply(Status::Success, Some(Msg::BatchSweepStatusRsp(no_version))),
            status_reply(Status::Success, Some(Msg::BatchSweepStatusRsp(bad_hash))),
            status_reply(
                Status::Unspecified,
                Some(Msg::BatchSweepStatusRsp(round_status())),
            ),
        ] {
            assert!(matches!(
                status_of(response),
                Err(CommandError::InvalidResponse)
            ));
        }
        for msg in [None, Some(Msg::SweepSignRsp(SweepSignRsp {}))] {
            assert!(matches!(
                status_of(status_reply(Status::Success, msg)),
                Err(CommandError::MissingMessage)
            ));
        }
    }
}
