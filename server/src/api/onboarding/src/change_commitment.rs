//! Registration is deployable before spend enforcement. Coverage is constrained
//! by the non-hardened protocol domain, independently of the spend-time ceiling.
use account::service::{FetchAccountInput, Service as AccountService};
use authn_authz::{Action, Authorization, AuthorizationRequirements};
use axum::{
    extract::{Path, State},
    Json,
};
use errors::ApiError;
use repository::{account::AccountRepository, anti_replay::AntiReplayRepository};
use serde::{Deserialize, Serialize};
use time::OffsetDateTime;
use tracing::instrument;
use types::account::{
    entities::Account,
    identifiers::{AccountId, KeysetId},
    spending::{ChangeCommitment, SpendingKeyset},
};
use utoipa::ToSchema;

#[derive(Clone, Debug, Serialize, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct RegisterChangeCommitmentRequest {
    pub root: String,
    pub range_start: u32,
    pub range_end: u32,
    pub leaf_version: u8,
}

impl RegisterChangeCommitmentRequest {
    fn validate(&self) -> Result<(), ApiError> {
        if self.root.len() != 64
            || !self
                .root
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        {
            return Err(ApiError::GenericBadRequest(
                "root must be 64 lowercase hex characters".to_owned(),
            ));
        }
        if self.leaf_version != 1 {
            return Err(ApiError::GenericBadRequest(
                "unsupported change commitment leaf version".to_owned(),
            ));
        }
        if self.range_start >= self.range_end || self.range_end > (1 << 31) {
            return Err(ApiError::GenericBadRequest(
                "invalid change commitment range".to_owned(),
            ));
        }
        // M is intentionally not checked: registered coverage may extend above it.
        Ok(())
    }

    fn authorization(
        &self,
        keyset_id: &KeysetId,
        hardware_type: types::account::entities::HardwareType,
    ) -> AuthorizationRequirements {
        AuthorizationRequirements::new(Action::RegisterChangeCommitment, hardware_type)
            .entity_id(keyset_id.to_string())
            .extra("lv", self.leaf_version.to_string())
            .extra("range", format!("{}..{}", self.range_start, self.range_end))
            .extra("root", &self.root)
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, ToSchema)]
pub struct RegisterChangeCommitmentResponse {
    pub change_commitment: ChangeCommitment,
}

/// Replays return the original success even if a later request replaced the root.
/// GET keysets is the authoritative read surface for the currently active root.
#[instrument(skip_all)]
#[utoipa::path(
    post,
    path = "/api/accounts/{account_id}/keysets/{keyset_id}/change-commitment",
    params(("account_id" = AccountId, Path, description = "Account ID"), ("keyset_id" = KeysetId, Path, description = "Keyset ID")),
    request_body = RegisterChangeCommitmentRequest,
    responses(
        (status = 200, description = "Commitment registered (or cached success on replay)", body = RegisterChangeCommitmentResponse),
        (status = 400, description = "Invalid commitment or non-private keyset"),
        (status = 403, description = "Invalid authorization"),
        (status = 404, description = "Keyset not found"),
        (status = 409, description = "Concurrent account change; retry the request")
    )
)]
pub async fn register_change_commitment(
    Path((account_id, keyset_id)): Path<(AccountId, KeysetId)>,
    auth: Authorization,
    State(account_service): State<AccountService>,
    State(account_repository): State<AccountRepository>,
    State(anti_replay_repository): State<AntiReplayRepository>,
    Json(request): Json<RegisterChangeCommitmentRequest>,
) -> Result<Json<RegisterChangeCommitmentResponse>, ApiError> {
    if auth.account_id != account_id {
        return Err(ApiError::GenericForbidden(
            "account path does not match authorization".to_owned(),
        ));
    }
    request.validate()?;
    let mut account = account_service
        .fetch_full_account(FetchAccountInput {
            account_id: &account_id,
        })
        .await?;
    let hardware_type = account
        .active_hardware_type()
        .map_err(|e| ApiError::GenericInternalApplicationError(e.to_string()))?;
    let authorization = request.authorization(&keyset_id, hardware_type);
    let keyset = account
        .spending_keysets
        .get_mut(&keyset_id)
        .ok_or_else(|| ApiError::GenericNotFound("keyset not found".to_owned()))?;
    let SpendingKeyset::PrivateMultiSig(private) = keyset else {
        return Err(ApiError::GenericBadRequest(
            "change commitments require a private keyset".to_owned(),
        ));
    };
    let commitment = ChangeCommitment {
        root: request.root,
        range_start: request.range_start,
        range_end: request.range_end,
        leaf_version: request.leaf_version,
        registered_at: OffsetDateTime::now_utc(),
    };
    private.change_commitment = Some(commitment.clone());
    let response = RegisterChangeCommitmentResponse {
        change_commitment: commitment,
    };
    let result = authorization
        .execute_with_account_update(
            &auth,
            &anti_replay_repository,
            &account_repository,
            Account::Full(account),
            response,
        )
        .await?;
    crate::metrics::CHANGE_COMMITMENT_REGISTRATION_SUCCESSES.add(1, &[]);
    Ok(Json(result))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn request() -> RegisterChangeCommitmentRequest {
        serde_json::from_str(include_str!(
            "../fixtures/change_commitment/registration_request.json"
        ))
        .unwrap()
    }

    #[test]
    fn validates_protocol_bounds_independently_of_window_size_and_m() {
        for (start, end, valid) in [
            (0, 1, true),
            (1, 1, false),
            (2, 1, false),
            (0, 4096, true),
            (0, 4097, true),
            (0, 8192, true),
            (0, 1 << 31, true),
            (10_500, 11_500, true),
            ((1 << 31) - 1, 1 << 31, true),
            (1 << 31, (1 << 31) + 1, false),
            (0, u32::MAX, false),
        ] {
            let r = RegisterChangeCommitmentRequest {
                range_start: start,
                range_end: end,
                ..request()
            };
            assert_eq!(r.validate().is_ok(), valid, "{start}..{end}");
        }
    }

    #[test]
    fn rejects_root_version_and_client_policy_override() {
        for root in [
            "ab".repeat(31),
            "ab".repeat(33),
            "AB".repeat(32),
            "gg".repeat(32),
            "0 ".repeat(32),
        ] {
            assert!(RegisterChangeCommitmentRequest { root, ..request() }
                .validate()
                .is_err());
        }
        assert!(RegisterChangeCommitmentRequest {
            leaf_version: 2,
            ..request()
        }
        .validate()
        .is_err());
        let mut value = serde_json::to_value(request()).unwrap();
        value["max_change_index"] = serde_json::json!(123456);
        assert!(serde_json::from_value::<RegisterChangeCommitmentRequest>(value).is_err());
    }

    #[test]
    fn wire_fixtures_round_trip_without_client_policy_metadata() {
        let registration: RegisterChangeCommitmentResponse = serde_json::from_str(include_str!(
            "../fixtures/change_commitment/registration_response.json"
        ))
        .unwrap();
        let replacement: RegisterChangeCommitmentResponse = serde_json::from_str(include_str!(
            "../fixtures/change_commitment/replacement_response.json"
        ))
        .unwrap();
        assert!(
            replacement.change_commitment.range_start > types::account::spending::MAX_CHANGE_INDEX
        );
        let json = serde_json::to_string(&registration).unwrap();
        assert_eq!(
            serde_json::from_str::<RegisterChangeCommitmentResponse>(&json).unwrap(),
            registration
        );
        for fixture in [
            include_str!("../fixtures/change_commitment/keysets_registered.json"),
            include_str!("../fixtures/change_commitment/keysets_unenrolled.json"),
            include_str!("../fixtures/change_commitment/keysets_older_server.json"),
        ] {
            let response: crate::routes::GetAccountKeysetsResponse =
                serde_json::from_str(fixture).unwrap();
            assert_eq!(response.keysets.len(), 1);
        }
    }
}
