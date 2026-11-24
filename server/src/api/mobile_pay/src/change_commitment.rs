//! Account-keyed rollout and wire errors for private Mobile Pay commitments.
//!
//! Staged rollout defaults off and fails open if the flag is unavailable. At
//! cutover, set `change_commitment_enforcement = "cutover"` in deployment config:
//! unknown flag values then enforce; explicit false remains a kill switch.
use errors::{ApiError, ErrorCode};
use feature_flags::{
    flag::{evaluate_flag_value, ContextKey},
    service::Service as FeatureFlagsService,
};
use serde::{Deserialize, Serialize};
use types::account::{identifiers::AccountId, spending::PrivateMultiSigSpendingKeyset};

use crate::{metrics, spend_rules::errors::SpendRuleCheckError};

pub const ENFORCEMENT_FLAG: &str = "f8e-mobile-pay-change-commitment-enforcement";

#[derive(Clone, Copy, Debug, Default, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum EnforcementMode {
    #[default]
    Staged,
    Cutover,
}

/// No client-controlled attributes: omitting or changing client headers cannot
/// remove an account from enforcement. Rollout targeting must use account keys.
pub fn enforced(
    service: &FeatureFlagsService,
    account_id: &AccountId,
    mode: EnforcementMode,
) -> bool {
    let context = ContextKey::Account(account_id.to_string(), Default::default());
    evaluate_flag_value::<bool>(service, ENFORCEMENT_FLAG, &context).unwrap_or_else(|error| {
        tracing::error!(%error, ?mode, "Change commitment enforcement flag unavailable");
        mode == EnforcementMode::Cutover
    })
}

pub(crate) fn require_commitment(
    keyset: &PrivateMultiSigSpendingKeyset,
) -> Result<(), SpendRuleCheckError> {
    if keyset.change_commitment.is_none() {
        metrics::CHANGE_COMMITMENT_REQUIRED.add(1, &[]);
        return Err(SpendRuleCheckError::ChangeCommitmentRequired);
    }
    Ok(())
}

pub(crate) fn api_error(error: &SpendRuleCheckError) -> Option<ApiError> {
    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct RangeDetail {
        range_start: u32,
        range_end: u32,
    }
    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct CeilingDetail {
        max_change_index: u32,
    }
    let (code, detail) = match error {
        SpendRuleCheckError::ChangeCommitmentRequired => {
            (ErrorCode::ChangeCommitmentRequired, None)
        }
        SpendRuleCheckError::ChangeProofInvalid {
            range_start,
            range_end,
        } => (
            ErrorCode::ChangeProofInvalid,
            Some(
                serde_json::to_string(&RangeDetail {
                    range_start: *range_start,
                    range_end: *range_end,
                })
                .expect("numeric detail"),
            ),
        ),
        SpendRuleCheckError::ChangeIndexLimitExceeded { max_change_index } => (
            ErrorCode::ChangeIndexLimitExceeded,
            Some(
                serde_json::to_string(&CeilingDetail {
                    max_change_index: *max_change_index,
                })
                .expect("numeric detail"),
            ),
        ),
        _ => return None,
    };
    Some(ApiError::Specific {
        code,
        detail,
        field: None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{error::SigningError, routes::Config, spend_rules::errors::SpendRuleCheckErrors};
    use axum::response::IntoResponse;

    #[tokio::test]
    async fn rollout_defaults_off_and_cutover_fails_closed() {
        let id = "urn:wallet-account:00000000000000000000000000"
            .parse()
            .unwrap();
        for (value, staged, cutover) in [
            (None, false, true),
            (Some("true"), true, true),
            (Some("false"), false, false),
            (Some("malformed"), false, true),
            (Some("42"), false, true),
        ] {
            let flags = value
                .map(|v| [(ENFORCEMENT_FLAG.to_string(), v.to_string())].into())
                .unwrap_or_default();
            let service = feature_flags::config::Config::new_with_overrides(flags)
                .to_service()
                .await
                .unwrap();
            assert_eq!(enforced(&service, &id, EnforcementMode::Staged), staged);
            assert_eq!(enforced(&service, &id, EnforcementMode::Cutover), cutover);
        }
        assert_eq!(EnforcementMode::default(), EnforcementMode::Staged);
        assert!(serde_json::from_str::<EnforcementMode>("\"unknown\"").is_err());
    }

    #[tokio::test]
    async fn enforcement_needs_no_separate_policy_and_old_config_defaults_off() {
        let id = "urn:wallet-account:00000000000000000000000000"
            .parse()
            .unwrap();
        let mut config: Config = serde_json::from_value(serde_json::json!({
            "use_local_currency_exchange": true,
            "wik_pub_key": "03078451e0c1e12743d2fdd93ae7d03d5cf7813d2f612de10904e1c6a0b87f7071"
        }))
        .unwrap();
        assert_eq!(
            config.change_commitment_enforcement,
            EnforcementMode::Staged
        );
        let absent = feature_flags::config::Config::new_with_overrides(Default::default())
            .to_service()
            .await
            .unwrap();
        assert!(!enforced(
            &absent,
            &id,
            config.change_commitment_enforcement
        ));
        let enabled = feature_flags::config::Config::new_with_overrides(
            [(ENFORCEMENT_FLAG.to_string(), "true".to_string())].into(),
        )
        .to_service()
        .await
        .unwrap();
        assert!(enforced(
            &enabled,
            &id,
            config.change_commitment_enforcement
        ));
        config.change_commitment_enforcement = EnforcementMode::Cutover;
        assert!(enforced(&absent, &id, config.change_commitment_enforcement));
    }

    #[tokio::test]
    async fn errors_match_app_wire_fixtures() {
        for (error, expected) in [
            (
                SpendRuleCheckError::ChangeCommitmentRequired,
                include_str!("../fixtures/change_commitment/required.json"),
            ),
            (
                SpendRuleCheckError::ChangeProofInvalid {
                    range_start: 900,
                    range_end: 1900,
                },
                include_str!("../fixtures/change_commitment/invalid_proof.json"),
            ),
            (
                SpendRuleCheckError::ChangeIndexLimitExceeded {
                    max_change_index: 10000,
                },
                include_str!("../fixtures/change_commitment/index_limit.json"),
            ),
        ] {
            let response = ApiError::from(SigningError::SpendRuleCheckFailed(
                SpendRuleCheckErrors(vec![error]),
            ))
            .into_response();
            assert_eq!(response.status(), axum::http::StatusCode::BAD_REQUEST);
            let actual = axum::body::to_bytes(response.into_body(), 4096)
                .await
                .unwrap();
            assert_eq!(std::str::from_utf8(&actual).unwrap(), expected.trim());
        }
    }
}
