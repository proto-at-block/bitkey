use next_gen::generator;

use crate::{
    command_interface::command,
    errors::CommandError,
    fwpb::{DeriveChangeCommitmentCmd, Status},
    wca::decode_and_check,
};

#[derive(Debug, Clone)]
pub enum DeriveChangeCommitmentResult {
    ConfirmationPending {
        response_handle: Vec<u8>,
        confirmation_handle: Vec<u8>,
    },
}

fn lowercase_hex(value: &str, len: usize) -> bool {
    value.len() == len
        && value
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

#[generator(yield(Vec<u8>), resume(Vec<u8>))]
fn derive_change_commitment(
    version: u32,
    range_start: u32,
    range_count: u32,
    leaf_version: u32,
    entity_id: String,
    nonce: String,
    token_binding: String,
) -> Result<DeriveChangeCommitmentResult, CommandError> {
    if version != 1
        || leaf_version != 1
        || range_count == 0
        || range_start
            .checked_add(range_count)
            .is_none_or(|end| end > (1 << 31))
        || entity_id.is_empty()
        || entity_id.len() > 64
        || entity_id
            .bytes()
            .any(|b| matches!(b, 0 | 0x1f | b',' | b'='))
        || !lowercase_hex(&nonce, 2)
        || !lowercase_hex(&token_binding, 64)
    {
        return Err(CommandError::InvalidArguments);
    }
    let apdu: apdu::Command = DeriveChangeCommitmentCmd {
        version,
        range_start,
        range_count,
        leaf_version,
        entity_id,
        nonce,
        token_binding,
    }
    .try_into()?;
    let data = yield_!(apdu.into());
    let wallet_rsp = decode_and_check(apdu::Response::from(data)).map_err(|error| match error {
        // Older firmware has no handler for this command. Preserve the upgrade outcome instead
        // of routing callers toward retrying or generic action-proof signing.
        CommandError::UnknownMessage => CommandError::FeatureNotSupported,
        other => other,
    })?;
    if Status::try_from(wallet_rsp.status) != Ok(Status::ConfirmationPending)
        || wallet_rsp.response_handle.len() != 32
        || wallet_rsp.confirmation_handle.len() != 32
    {
        return Err(CommandError::InvalidResponse);
    }
    Ok(DeriveChangeCommitmentResult::ConfirmationPending {
        response_handle: wallet_rsp.response_handle,
        confirmation_handle: wallet_rsp.confirmation_handle,
    })
}

command!(DeriveChangeCommitment = derive_change_commitment -> DeriveChangeCommitmentResult,
    version: u32,
    range_start: u32,
    range_count: u32,
    leaf_version: u32,
    entity_id: String,
    nonce: String,
    token_binding: String
);

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        command_interface::{Command, State},
        fwpb::{wallet_cmd::Msg, WalletCmd, WalletRsp},
    };
    use prost::Message;

    fn command() -> DeriveChangeCommitment {
        DeriveChangeCommitment::new(1, 17, 5, 1, "keyset".into(), "0f".into(), "ab".repeat(32))
    }

    fn response(status: Status, response_handle: Vec<u8>, confirmation_handle: Vec<u8>) -> Vec<u8> {
        let mut bytes = WalletRsp {
            status: status.into(),
            response_handle,
            confirmation_handle,
            ..Default::default()
        }
        .encode_to_vec();
        bytes.extend_from_slice(&[0x90, 0x00]);
        bytes
    }

    #[test]
    fn request_and_confirmation_handles() -> Result<(), CommandError> {
        let command = command();
        let State::Data {
            response: apdu_bytes,
        } = command.next(vec![])?
        else {
            panic!("expected APDU")
        };
        assert_ne!(apdu_bytes[4], 0);
        let request = WalletCmd::decode(&apdu_bytes[5..]).unwrap();
        let Some(Msg::DeriveChangeCommitmentCmd(request)) = request.msg else {
            panic!("wrong command")
        };
        assert_eq!(request.version, 1);
        assert_eq!(request.leaf_version, 1);
        assert_eq!((request.range_start, request.range_count), (17, 5));
        assert_eq!(request.entity_id, "keyset");
        assert_eq!(request.nonce, "0f");
        assert_eq!(request.token_binding, "ab".repeat(32));
        let State::Result {
            value:
                DeriveChangeCommitmentResult::ConfirmationPending {
                    response_handle,
                    confirmation_handle,
                },
        } = command.next(response(
            Status::ConfirmationPending,
            vec![1; 32],
            vec![2; 32],
        ))?
        else {
            panic!("expected confirmation")
        };
        assert_eq!(response_handle, vec![1; 32]);
        assert_eq!(confirmation_handle, vec![2; 32]);
        Ok(())
    }

    #[test]
    fn rejects_invalid_requests_before_transmitting() {
        let valid = DeriveChangeCommitmentCmd {
            version: 1,
            range_start: 0,
            range_count: 1,
            leaf_version: 1,
            entity_id: "keyset".into(),
            nonce: "0f".into(),
            token_binding: "ab".repeat(32),
        };
        let mut invalid = vec![];
        for (start, count) in [(0, 0), (1 << 31, 1), (u32::MAX, 2)] {
            invalid.push(DeriveChangeCommitmentCmd {
                range_start: start,
                range_count: count,
                ..valid.clone()
            });
        }
        invalid.push(DeriveChangeCommitmentCmd {
            version: 2,
            ..valid.clone()
        });
        invalid.push(DeriveChangeCommitmentCmd {
            leaf_version: 2,
            ..valid.clone()
        });
        for entity_id in [
            "".into(),
            "a".repeat(65),
            "a,b".into(),
            "a=b".into(),
            "a\x1fb".into(),
            "a\0b".into(),
        ] {
            invalid.push(DeriveChangeCommitmentCmd {
                entity_id,
                ..valid.clone()
            });
        }
        for nonce in ["f", "fff", "FF", "gg"] {
            invalid.push(DeriveChangeCommitmentCmd {
                nonce: nonce.into(),
                ..valid.clone()
            });
        }
        for token_binding in [
            "a".repeat(63),
            "a".repeat(65),
            "AB".repeat(32),
            "zz".repeat(32),
        ] {
            invalid.push(DeriveChangeCommitmentCmd {
                token_binding,
                ..valid.clone()
            });
        }
        for request in invalid {
            let command = DeriveChangeCommitment::new(
                request.version,
                request.range_start,
                request.range_count,
                request.leaf_version,
                request.entity_id,
                request.nonce,
                request.token_binding,
            );
            assert!(matches!(
                command.next(vec![]),
                Err(CommandError::InvalidArguments)
            ));
        }
    }

    #[test]
    fn rejects_unexpected_response_and_preserves_unsupported_status() {
        for (status, response_handle, confirmation_handle) in [
            (Status::Success, vec![1; 32], vec![2; 32]),
            (Status::ConfirmationPending, vec![], vec![2; 32]),
            (Status::ConfirmationPending, vec![1; 32], vec![2; 31]),
        ] {
            let command = command();
            command.next(vec![]).unwrap();
            assert!(matches!(
                command.next(response(status, response_handle, confirmation_handle)),
                Err(CommandError::InvalidResponse)
            ));
        }
        for status in [Status::FeatureNotSupported, Status::UnknownMessage] {
            let command = command();
            command.next(vec![]).unwrap();
            assert!(matches!(
                command.next(response(status, vec![], vec![])),
                Err(CommandError::FeatureNotSupported)
            ));
        }
    }

    #[test]
    fn accepts_maximum_field_sizes_and_last_index() {
        let command = DeriveChangeCommitment::new(
            1,
            (1 << 31) - 1,
            1,
            1,
            "e".repeat(64),
            "ff".into(),
            "cd".repeat(32),
        );
        assert!(matches!(command.next(vec![]), Ok(State::Data { .. })));
    }
}
