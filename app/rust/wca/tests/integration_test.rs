mod helpers;

#[cfg(feature = "pcsc")]
mod recordings {
    use std::str::FromStr;

    use bdk_wallet::{KeychainKind, Wallet};
    use bitcoin::{
        bip32::ChildNumber,
        hashes::{sha256, Hash as _},
        psbt::Psbt as PartiallySignedTransaction,
        secp256k1::{Message, Secp256k1},
        Amount,
    };
    use miniscript::{descriptor::DescriptorXKey, Descriptor, DescriptorPublicKey};
    use wca::{fwpb::BtcNetwork::Signet, pcsc::Performer};

    use crate::helpers::{expectations::Expectations, pcsc::RecordingTransactor};

    #[test]
    fn test_authentication() {
        let expectations = Expectations::new("authentication");
        let rt = RecordingTransactor::new(&expectations).unwrap();

        let challenge = "0123456789abcdef".as_bytes();
        let message = Message::from_digest(sha256::Hash::hash(challenge).to_byte_array());

        let authentication_key = rt
            .perform(wca::commands::GetAuthenticationKey::new())
            .unwrap();
        let signature = rt
            .perform(wca::commands::SignChallenge::new(challenge.to_vec(), false))
            .unwrap();

        Secp256k1::new()
            .verify_ecdsa(&message, &signature, &authentication_key)
            .unwrap();
    }

    fn extend_descriptor_public_key(
        origin: &DescriptorPublicKey,
        path: &[ChildNumber],
    ) -> DescriptorPublicKey {
        match origin {
            DescriptorPublicKey::Single(_) => unimplemented!(),
            DescriptorPublicKey::MultiXPub(_) => unimplemented!(),
            DescriptorPublicKey::XPub(xpub) => DescriptorPublicKey::XPub(DescriptorXKey {
                derivation_path: xpub.derivation_path.extend(path),
                origin: xpub.origin.clone(),
                ..*xpub
            }),
        }
    }

    fn get_funded_wallet(base: &DescriptorPublicKey) -> Wallet {
        let spending: DescriptorPublicKey =
            extend_descriptor_public_key(base, &[ChildNumber::Normal { index: 0 }]);
        let change: DescriptorPublicKey =
            extend_descriptor_public_key(base, &[ChildNumber::Normal { index: 1 }]);
        let descriptor = Descriptor::<DescriptorPublicKey>::new_wpkh(spending).unwrap();
        let change_descriptor = Descriptor::<DescriptorPublicKey>::new_wpkh(change).unwrap();
        let (wallet, _) = bdk_wallet::test_utils::get_funded_wallet(
            &descriptor.to_string(),
            &change_descriptor.to_string(),
        );
        wallet
    }

    fn normal_transaction(
        from: &mut Wallet,
        to: &mut Wallet,
        amount: u64,
    ) -> PartiallySignedTransaction {
        let destination = to.reveal_next_address(KeychainKind::External);

        let mut builder = from.build_tx();
        builder
            .add_recipient(destination.script_pubkey(), Amount::from_sat(amount))
            .ordering(bdk_wallet::TxOrdering::Untouched); // A deterministic PSBT is nice for testing purposes.
        builder.finish().unwrap()
    }

    fn drain_wallet(from: &mut Wallet, to: &mut Wallet) -> PartiallySignedTransaction {
        let destination = to.reveal_next_address(KeychainKind::External);

        let mut builder = from.build_tx();
        builder.drain_wallet().drain_to(destination.script_pubkey());
        builder.finish().unwrap()
    }

    fn is_finalized(psbt: &PartiallySignedTransaction) -> bool {
        psbt.inputs
            .iter()
            .all(|input| input.final_script_sig.is_some() || input.final_script_witness.is_some())
    }

    #[ignore]
    #[test]
    fn test_spending_derive() {
        let expectations = Expectations::new("spending-derive");
        let rt = RecordingTransactor::new(&expectations).unwrap();

        let source = {
            let a = rt
                .perform(wca::commands::GetInitialSpendingKey::new(Signet))
                .unwrap();
            let b = rt
                .perform(wca::commands::GetInitialSpendingKey::new(Signet))
                .unwrap();
            assert_eq!(a, b);
            miniscript::DescriptorPublicKey::from_str(&a.dpub).unwrap()
        };

        let destination = {
            let a = rt
                .perform(wca::commands::GetNextSpendingKey::new(
                    vec![source.clone()],
                    Signet,
                ))
                .unwrap();
            let b = rt
                .perform(wca::commands::GetNextSpendingKey::new(
                    vec![source.clone()],
                    Signet,
                ))
                .unwrap();
            assert_eq!(a, b);
            DescriptorPublicKey::from_str(&a.dpub).unwrap()
        };

        assert_ne!(source, destination);

        let mut source_wallet = get_funded_wallet(&source);
        let mut destination_wallet = get_funded_wallet(&destination);
        let unsigned = normal_transaction(&mut source_wallet, &mut destination_wallet, 5000);
        let mut signed = rt
            .perform(wca::commands::SignTransaction::new(
                unsigned,
                source.master_fingerprint(),
                false,
            ))
            .unwrap();
        assert!(is_finalized(&signed));
        let finalized = source_wallet
            .finalize_psbt(&mut signed, Default::default())
            .unwrap();
        assert!(finalized);
    }

    #[ignore]
    #[test]
    fn test_drain_derive() {
        let expectations = Expectations::new("drain-derive");
        let rt = RecordingTransactor::new(&expectations).unwrap();

        let source = {
            let a = rt
                .perform(wca::commands::GetInitialSpendingKey::new(Signet))
                .unwrap();
            let b = rt
                .perform(wca::commands::GetInitialSpendingKey::new(Signet))
                .unwrap();
            assert_eq!(a, b);
            miniscript::DescriptorPublicKey::from_str(&a.dpub).unwrap()
        };

        let destination = {
            let a = rt
                .perform(wca::commands::GetNextSpendingKey::new(
                    vec![source.clone()],
                    Signet,
                ))
                .unwrap();
            let b = rt
                .perform(wca::commands::GetNextSpendingKey::new(
                    vec![source.clone()],
                    Signet,
                ))
                .unwrap();
            assert_eq!(a, b);
            DescriptorPublicKey::from_str(&a.dpub).unwrap()
        };

        assert_ne!(source, destination);

        let mut source_wallet = get_funded_wallet(&source);
        let mut destination_wallet = get_funded_wallet(&destination);
        let unsigned = drain_wallet(&mut source_wallet, &mut destination_wallet);
        let mut signed = rt
            .perform(wca::commands::SignTransaction::new(
                unsigned,
                source.master_fingerprint(),
                false,
            ))
            .unwrap();
        assert!(is_finalized(&signed));
        let finalized = source_wallet
            .finalize_psbt(&mut signed, Default::default())
            .unwrap();
        assert!(finalized);
    }
}

/// Batch sweep commands against firmware.
///
/// The recordings come from core-sim (see helpers/core_sim.rs):
/// - `batch-sweep-*.json`: core-sim-w3 with the batch commands registered,
///   where every batch command answers FEATURE_NOT_SUPPORTED.
/// - `batch-sweep-old-firmware-*.json`: core-sim-w3 built from ade3d76b46,
///   before the batch commands existed.
#[cfg(feature = "pcsc")]
mod batch_sweep_recordings {
    use std::fmt::Debug;

    use prost::Message;
    use wca::{
        command_interface::{Command, State},
        commands::{
            BatchSweepFinalize, BatchSweepGetSignatures, BatchSweepGetStatus, BatchSweepStart,
            BatchSweepStatus, BatchSweepTransfer, BtcDisplayUnit, SweepXpub,
            BATCH_SWEEP_CHUNK_SIZE, BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE,
        },
        errors::CommandError,
        fwpb::{
            unlock_device_rsp::UnlockDeviceRspStatus, wallet_cmd, wallet_rsp::Msg,
            BatchSweepGetSignaturesRsp, BatchSweepStatusRsp, BatchSweepTransferCmd,
            BatchSweepTransferRsp, Status, UnlockDeviceCmd, WalletCmd, WalletRsp,
        },
        pcsc::Transactor,
    };

    use crate::helpers::{expectations::Expectations, pcsc::RecordingTransactor};

    /// Same value as wca's mock-time timestamp, so raw commands look like the
    /// wrapped ones.
    const TIMESTAMP: u32 = 1234567890;

    /// Sends a raw WalletCmd as a single WCA proto APDU and decodes the reply.
    fn send_raw(rt: &impl Transactor, msg: wallet_cmd::Msg) -> WalletRsp {
        let payload = WalletCmd {
            msg: Some(msg),
            timestamp: TIMESTAMP,
        }
        .encode_to_vec();
        let size = (payload.len() as u16).to_be_bytes();
        let apdu = apdu::Command::new(0x87, 0x75, size[0], size[1], payload).serialize();
        decode_reply(&rt.transmit(&apdu).expect("transmit"))
    }

    fn decode_reply(response: &[u8]) -> WalletRsp {
        let response = apdu::Response::from(response.to_vec());
        assert!(
            response.is_ok(),
            "status word {:02x}{:02x}",
            response.sw1,
            response.sw2
        );
        WalletRsp::decode(response.data.as_slice()).expect("reply decodes as WalletRsp")
    }

    /// Runs a single-APDU command and returns both the raw reply and the
    /// wrapper's result.
    fn send<V: Debug>(
        rt: &impl Transactor,
        command: impl Command<V, CommandError>,
    ) -> (WalletRsp, Result<V, CommandError>) {
        let State::Data { response: apdu } = command.next(vec![]).expect("first APDU") else {
            panic!("expected an APDU");
        };
        let response = rt.transmit(&apdu).expect("transmit");
        let reply = decode_reply(&response);
        let result = match command.next(response) {
            Ok(State::Result { value }) => Ok(value),
            Ok(State::Data { .. }) => panic!("expected a single APDU"),
            Err(error) => Err(error),
        };
        (reply, result)
    }

    /// `unlock_device_cmd` (not in prod builds): core-sim starts locked and
    /// every batch command is `auth: always`.
    fn unlock(rt: &impl Transactor) {
        let reply = send_raw(rt, wallet_cmd::Msg::UnlockDeviceCmd(UnlockDeviceCmd {}));
        let Some(Msg::UnlockDeviceRsp(rsp)) = reply.msg else {
            panic!("unexpected unlock reply {reply:?}");
        };
        assert_eq!(rsp.rsp_status(), UnlockDeviceRspStatus::Success);
    }

    fn xpub(prefix: u8, fill: u8) -> SweepXpub {
        SweepXpub {
            pubkey: [vec![prefix], vec![fill; 32]].concat(),
            chaincode: vec![fill.wrapping_add(1); 32],
        }
    }

    /// Every command once, each at its largest encoded size.
    fn largest_start() -> BatchSweepStart {
        BatchSweepStart::new(
            u32::MAX,
            xpub(0x02, 0xa1),
            xpub(0x03, 0xb1),
            u32::MAX,
            u32::MAX,
            BtcDisplayUnit::Satoshi,
        )
    }

    fn largest_transfer() -> BatchSweepTransfer {
        BatchSweepTransfer::new(u32::MAX, vec![0xee; BATCH_SWEEP_CHUNK_SIZE])
    }

    fn largest_finalize() -> BatchSweepFinalize {
        BatchSweepFinalize::new(vec![0x5a; 32])
    }

    fn largest_get_signatures() -> BatchSweepGetSignatures {
        BatchSweepGetSignatures::new(
            u32::MAX - BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE,
            BATCH_SWEEP_MAX_SIGNATURES_PER_PAGE,
        )
    }

    fn assert_feature_not_supported<V: Debug>(
        name: &str,
        (reply, result): (WalletRsp, Result<V, CommandError>),
        expected_msg: Option<Msg>,
    ) {
        assert_eq!(
            reply.status(),
            Status::FeatureNotSupported,
            "{name}: reply {reply:?}"
        );
        assert_eq!(reply.msg, expected_msg, "{name}: response message");
        assert!(
            matches!(result, Err(CommandError::FeatureNotSupported)),
            "{name}: wrapper returned {result:?}"
        );
    }

    #[test]
    fn test_batch_sweep_commands() {
        let expectations = Expectations::new("batch-sweep");
        let rt = RecordingTransactor::new(&expectations).unwrap();

        // Locked: the firmware answers UNAUTHENTICATED before it looks at the
        // command, and the status wrapper must not read that as Unsupported.
        let (reply, result) = send(&rt, BatchSweepGetStatus::new());
        assert_eq!(reply.status(), Status::Unauthenticated, "{reply:?}");
        assert!(
            matches!(result, Err(CommandError::Unauthenticated)),
            "{result:?}"
        );

        unlock(&rt);

        // Every command decodes and routes to the key_manager stub, which
        // answers FEATURE_NOT_SUPPORTED (not UNKNOWN_MESSAGE), with the
        // command's response tag where it has one.
        assert_feature_not_supported("start", send(&rt, largest_start()), None);
        assert_feature_not_supported(
            "transfer",
            send(&rt, largest_transfer()),
            Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp::default())),
        );
        assert_feature_not_supported("finalize", send(&rt, largest_finalize()), None);
        assert_feature_not_supported(
            "get_signatures",
            send(&rt, largest_get_signatures()),
            Some(Msg::BatchSweepGetSignaturesRsp(
                BatchSweepGetSignaturesRsp::default(),
            )),
        );

        let (reply, result) = send(&rt, BatchSweepGetStatus::new());
        assert_eq!(reply.status(), Status::FeatureNotSupported, "{reply:?}");
        assert_eq!(
            reply.msg,
            Some(Msg::BatchSweepStatusRsp(BatchSweepStatusRsp::default()))
        );
        assert_eq!(result.unwrap(), BatchSweepStatus::Unsupported);

        // A transfer one byte over chunk_data's max_size fails to decode. The
        // stub answers INVALID_ARGUMENT with the transfer response tag. This is
        // the host-build path: embedded builds assert in proto_get_cmd first.
        let reply = send_raw(
            &rt,
            wallet_cmd::Msg::BatchSweepTransferCmd(BatchSweepTransferCmd {
                sequence_id: 0,
                chunk_data: vec![0xee; BATCH_SWEEP_CHUNK_SIZE + 1],
            }),
        );
        assert_eq!(reply.status(), Status::InvalidArgument, "{reply:?}");
        assert_eq!(
            reply.msg,
            Some(Msg::BatchSweepTransferRsp(BatchSweepTransferRsp::default()))
        );
    }

    /// Recorded against core-sim-w3 built from ade3d76b46 (origin/main before
    /// the batch commands), so the replies are what released firmware without
    /// them sends:
    ///
    /// ```sh
    /// git worktree add --detach ../old ade3d76b46 && cd ../old
    /// git submodule update --init --recursive
    /// cd firmware && inv build.core-sim
    /// cd <this repo>/app/rust
    /// CORE_SIM_BIN=<old>/firmware/build/core-sim/app/core-sim/core-sim-w3 \
    ///   UPDATE_EXPECT=1 cargo test -p wca --all-features --test integration_test \
    ///   batch_sweep_status_old_firmware -- --test-threads 1
    /// ```
    #[test]
    fn test_batch_sweep_status_old_firmware() {
        let expectations = Expectations::new("batch-sweep-old-firmware");
        let rt = RecordingTransactor::new(&expectations).unwrap();

        unlock(&rt);

        let (reply, result) = send(&rt, BatchSweepGetStatus::new());
        assert_eq!(reply.status(), Status::UnknownMessage, "{reply:?}");
        assert_eq!(result.unwrap(), BatchSweepStatus::Unsupported);

        // The other commands get the same reply; their wrappers return it as
        // an error.
        for (name, (reply, unknown)) in [
            ("start", unit(send(&rt, largest_start()))),
            ("transfer", unit(send(&rt, largest_transfer()))),
            ("finalize", unit(send(&rt, largest_finalize()))),
            ("get_signatures", unit(send(&rt, largest_get_signatures()))),
        ] {
            assert_eq!(reply.status(), Status::UnknownMessage, "{name}: {reply:?}");
            assert!(unknown, "{name}: wrapper did not return UnknownMessage");
        }
    }

    /// Reduces a result to "was it CommandError::UnknownMessage" so results of
    /// different commands fit in one array.
    fn unit<V>((reply, result): (WalletRsp, Result<V, CommandError>)) -> (WalletRsp, bool) {
        (reply, matches!(result, Err(CommandError::UnknownMessage)))
    }
}
