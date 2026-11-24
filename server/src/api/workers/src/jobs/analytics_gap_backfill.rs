//! One-off job that rebuilds analytics events missing between Jul 13 and Aug 13 2026 UTC.
//!
//! Onboarding completion and Recovery Contact / beneficiary invitations are recorded in our own
//! database with their original timestamps, so this job re-sends the app events the app would
//! have sent (`ACTION_APP_ACCOUNT_CREATED` and the invite-sent screen impressions), with
//! `event_time` set to the original time. They land in the regular tables. The server doesn't
//! know the customer's device, so each account gets a synthetic `backfill-<account id>` device
//! and installation ID. It defaults to a dry run that only logs counts.

use std::{collections::HashMap, str::FromStr};

use account::service::Service as AccountService;
use analytics::{
    destination::{segment_tracker::BACKFILL_ID_PREFIX, tracker::Tracker},
    routes::definitions::{Action, Event, EventBundle, HardwareInfo, PlatformInfo},
};
use repository::{consent::ConsentRepository, recovery::social::SocialRecoveryRepository};
use time::{format_description::well_known::Rfc3339, OffsetDateTime};
use tracing::{event, instrument, Level};
use types::{
    account::{
        bitcoin::Network,
        entities::{Account, FullAccount, Touchpoint},
        identifiers::{AccountId, KeysetId},
        spending::SpendingKeyset,
    },
    consent::Consent,
    recovery::{social::relationship::RecoveryRelationship, trusted_contacts::TrustedContactRole},
};
use ulid::Ulid;

use crate::error::WorkerError;

/// The analytics batch API accepts up to 500KB per request; these events are well under 1KB each.
const BATCH_SIZE: usize = 100;

/// The customer app's ID. The analytics models only read events from this app.
const CUSTOMER_APP_ID: &str = "world.bitkey.app";
/// Screen IDs the app reports when a Recovery Contact or beneficiary invitation is sent.
const RECOVERY_CONTACT_INVITE_SENT_SCREEN_ID: &str = "TC_ENROLLMENT_INVITE_SENT";
const BENEFICIARY_INVITE_SENT_SCREEN_ID: &str = "TC_BENEFICIARY_ENROLLMENT_INVITE_SENT";
/// The server has recorded an onboarding ToS acceptance on every completion since March 2024.
/// Accounts set up before this have none from onboarding, so their earliest one comes from a
/// later call, such as the app's restore failsafe, not from when `ACTION_APP_ACCOUNT_CREATED`
/// fired.
const TOS_ACCEPTANCE_RECORDED_SINCE: OffsetDateTime = time::macros::datetime!(2024-04-01 00:00 UTC);

#[derive(Debug, Clone, Copy)]
pub struct BackfillWindow {
    pub start: OffsetDateTime,
    pub end: OffsetDateTime,
}

impl BackfillWindow {
    fn contains(&self, time: &OffsetDateTime) -> bool {
        *time >= self.start && *time < self.end
    }
}

#[derive(Debug, Default, PartialEq)]
pub struct BackfillSummary {
    pub accounts_created: usize,
    pub accounts_created_without_serial: usize,
    /// Accounts created in the window and onboarded, but with no ToS acceptance record, so no
    /// completion time. Not sent.
    pub onboarded_accounts_without_completion_time: usize,
    pub recovery_contacts_added: usize,
    pub beneficiaries_added: usize,
    /// Invitations created in the window that were never accepted. An invitation is saved before
    /// the customer shares it, so there's no evidence these were shared. Not sent.
    pub invitations_not_accepted: usize,
}

/// Finds accounts that completed onboarding and recovery relationships created in `window` and,
/// when `tracker` is provided, sends one app event per record through it. With no `tracker`, only
/// logs counts.
#[instrument(skip(
    account_service,
    consent_repository,
    social_recovery_repository,
    tracker
))]
pub async fn handler(
    account_service: &AccountService,
    consent_repository: &ConsentRepository,
    social_recovery_repository: &SocialRecoveryRepository,
    tracker: Option<&Tracker>,
    window: BackfillWindow,
) -> Result<BackfillSummary, WorkerError> {
    event!(Level::INFO, "Starting analytics gap backfill");
    let accounts = account_service.fetch_accounts().await?;
    let onboarding_completed_at = onboarding_completion_times(
        &consent_repository
            .fetch_onboarding_tos_acceptances()
            .await?,
    );
    let relationships = social_recovery_repository
        .fetch_recovery_relationships_created_between(&window.start, &window.end)
        .await?;
    event!(
        Level::INFO,
        "Fetched {} accounts, {} onboarding completions and {} recovery relationships",
        accounts.len(),
        onboarding_completed_at.len(),
        relationships.len()
    );

    let (events, summary) =
        build_backfill_events(&accounts, &onboarding_completed_at, &relationships, window)?;
    event!(Level::INFO, "Backfill summary: {summary:?}");

    let Some(tracker) = tracker else {
        event!(Level::INFO, "Dry run, not sending {} events", events.len());
        return Ok(summary);
    };

    for (i, chunk) in events.chunks(BATCH_SIZE).enumerate() {
        tracker
            .track_checked(EventBundle {
                events: chunk.to_vec(),
                server_events: vec![],
            })
            .await
            .map_err(|e| WorkerError::AnalyticsError(e.to_string()))?;
        event!(
            Level::INFO,
            "Sent batch {} ({} of {} events)",
            i + 1,
            (i * BATCH_SIZE + chunk.len()),
            events.len()
        );
    }

    Ok(summary)
}

/// When each account completed onboarding. The server records a ToS acceptance on every
/// completion call, and the app can call it more than once, so the earliest one counts.
pub(crate) fn onboarding_completion_times(
    consents: &[Consent],
) -> HashMap<AccountId, OffsetDateTime> {
    let mut completed_at: HashMap<AccountId, OffsetDateTime> = HashMap::new();
    for consent in consents {
        let Consent::OnboardingTosAcceptance(acceptance) = consent else {
            continue;
        };
        let fields = &acceptance.common_fields;
        completed_at
            .entry(fields.account_id.clone())
            .and_modify(|time| *time = (*time).min(fields.created_at))
            .or_insert(fields.created_at);
    }
    completed_at
}

/// `ACTION_APP_ACCOUNT_CREATED` fired when the app finished onboarding, right after telling the
/// server, so accounts are dated by `onboarding_completed_at`. That also covers Lite accounts
/// upgraded later, which keep their Lite `created_at`.
pub(crate) fn build_backfill_events(
    accounts: &[Account],
    onboarding_completed_at: &HashMap<AccountId, OffsetDateTime>,
    relationships: &[RecoveryRelationship],
    window: BackfillWindow,
) -> Result<(Vec<Event>, BackfillSummary), time::error::Format> {
    let mut summary = BackfillSummary::default();
    let mut events = Vec::new();

    let customer_accounts: Vec<&FullAccount> =
        accounts.iter().filter_map(customer_full_account).collect();

    for account in &customer_accounts {
        if !account.common_fields.onboarding_complete
            || full_account_since(account) < TOS_ACCEPTANCE_RECORDED_SINCE
        {
            continue;
        }
        let Some(completed_at) = onboarding_completed_at.get(&account.id) else {
            // Every completion since TOS_ACCEPTANCE_RECORDED_SINCE should have one; count the
            // ones that might belong in the window so a gap shows up in the summary.
            if window.contains(&account.common_fields.created_at) {
                summary.onboarded_accounts_without_completion_time += 1;
            }
            continue;
        };
        if !window.contains(completed_at) {
            continue;
        }
        let serial = original_hardware_serial(account);
        if serial.is_none() {
            summary.accounts_created_without_serial += 1;
        }
        summary.accounts_created += 1;
        events.push(backfill_event(
            account,
            serial,
            Action::AppAccountCreated,
            "",
            completed_at,
        )?);
    }

    let customer_accounts_by_id: HashMap<&AccountId, &FullAccount> = customer_accounts
        .iter()
        .map(|account| (&account.id, *account))
        .collect();

    for relationship in relationships {
        let common_fields = relationship.common_fields();
        let Some(account) = customer_accounts_by_id.get(&common_fields.customer_account_id) else {
            continue;
        };
        if !window.contains(&common_fields.created_at) {
            continue;
        }
        // The app shows the invite-sent screen once the invitation is shared, a step after the
        // invitation is saved that the customer can leave. Acceptance shows it was shared.
        if matches!(relationship, RecoveryRelationship::Invitation(_)) {
            summary.invitations_not_accepted += 1;
            continue;
        }
        // A single relationship can carry both roles; count it once per role, as the app would.
        for role in &common_fields.trusted_contact_info.roles {
            let screen_id = match role {
                TrustedContactRole::SocialRecoveryContact => {
                    summary.recovery_contacts_added += 1;
                    RECOVERY_CONTACT_INVITE_SENT_SCREEN_ID
                }
                TrustedContactRole::Beneficiary => {
                    summary.beneficiaries_added += 1;
                    BENEFICIARY_INVITE_SENT_SCREEN_ID
                }
            };
            events.push(backfill_event(
                account,
                hardware_serial_at(account, &common_fields.created_at),
                Action::AppScreenImpression,
                screen_id,
                &common_fields.created_at,
            )?);
        }
    }

    Ok((events, summary))
}

/// An app event for `account` at its original time, with the fields the analytics models need:
/// the customer app ID, a non-empty device ID and the hardware serial, empty if unknown. Fields
/// the server doesn't know (device model, OS, app version, country) are left empty.
fn backfill_event(
    account: &FullAccount,
    serial: Option<String>,
    action: Action,
    screen_id: &str,
    event_time: &OffsetDateTime,
) -> Result<Event, time::error::Format> {
    let backfill_id = format!("{BACKFILL_ID_PREFIX}{}", account.id);
    Ok(Event {
        event_time: event_time.format(&Rfc3339)?,
        action: action.into(),
        account_id: account.id.to_string(),
        app_device_id: backfill_id.clone(),
        app_installation_id: backfill_id,
        screen_id: screen_id.to_owned(),
        hw_info: Some(HardwareInfo {
            serial_number: serial.unwrap_or_default(),
            hw_paired: true,
            ..Default::default()
        }),
        platform_info: Some(PlatformInfo {
            app_id: CUSTOMER_APP_ID.to_owned(),
            ..Default::default()
        }),
        ..Default::default()
    })
}

/// Mainnet, non-test, non-internal full accounts. Unlike the balance histogram this doesn't
/// require a touchpoint, since `ACTION_APP_ACCOUNT_CREATED` didn't either.
fn customer_full_account(account: &Account) -> Option<&FullAccount> {
    let Account::Full(full_account) = account else {
        return None;
    };
    let common_fields = &full_account.common_fields;
    let is_mainnet = full_account
        .active_spending_keyset()
        .is_some_and(|keyset| keyset.network() == Network::BitcoinMain);

    (is_mainnet
        && !common_fields.properties.is_test_account
        && !has_internal_email(&common_fields.touchpoints))
    .then_some(full_account)
}

/// Email domains of internal accounts, matched exactly or as a parent domain.
const INTERNAL_EMAIL_DOMAINS: [&str; 3] = ["bitkey.build", "squareup.com", "block.xyz"];
const INTEGRATION_TEST_EMAIL: &str = "integration-test@wallet.build";

/// Like the balance histogram's internal filter, but compares the address's domain, ignoring
/// case, so a customer at `notblock.xyz` isn't excluded and `BLOCK.XYZ` is.
fn has_internal_email(touchpoints: &[Touchpoint]) -> bool {
    touchpoints.iter().any(|touchpoint| match touchpoint {
        Touchpoint::Email { email_address, .. } => is_internal_email(email_address),
        _ => false,
    })
}

fn is_internal_email(email_address: &str) -> bool {
    let email_address = email_address.trim().to_ascii_lowercase();
    if email_address == INTEGRATION_TEST_EMAIL {
        return true;
    }
    let Some((_, domain)) = email_address.rsplit_once('@') else {
        return false;
    };
    INTERNAL_EMAIL_DOMAINS.iter().any(|internal| {
        domain == *internal
            || domain
                .strip_suffix(internal)
                .is_some_and(|prefix| prefix.ends_with('.'))
    })
}

/// The hardware serial attested on the account's oldest keyset, the one it was created with.
/// Keyset IDs are ULIDs, so the smallest is the oldest. `None` if that keyset has no attested
/// serial, since a later keyset's serial may be a replacement unit.
fn original_hardware_serial(account: &FullAccount) -> Option<String> {
    account
        .spending_keysets
        .iter()
        .min_by_key(|(id, _)| id.to_string())
        .and_then(|(_, keyset)| attested_serial(keyset))
}

/// The hardware serial attested on the keyset that was active at `time`, so an event after a
/// hardware replacement gets the replacement's serial. That's the newest keyset created by then,
/// but a keyset can be created and never rotated to active, and accounts keep no activation
/// history. So the serial is used only if that keyset is the oldest one, which the account was
/// created with, or the currently active one. `None` otherwise, or if that keyset has no attested
/// serial, since an older keyset's serial may be a replaced unit.
fn hardware_serial_at(account: &FullAccount, time: &OffsetDateTime) -> Option<String> {
    let oldest_keyset_id = account
        .spending_keysets
        .keys()
        .min_by_key(|id| id.to_string())?;
    account
        .spending_keysets
        .iter()
        .filter_map(|(id, keyset)| Some((keyset_created_at(id)?, id, keyset)))
        .filter(|(created_at, _, _)| created_at <= time)
        .max_by_key(|(created_at, _, _)| *created_at)
        .filter(|(_, id, _)| *id == oldest_keyset_id || **id == account.active_keyset_id)
        .and_then(|(_, _, keyset)| attested_serial(keyset))
}

/// When the account's first spending keyset was created, which is when onboarding as a full
/// account began. Falls back to `created_at` if no keyset ID parses.
fn full_account_since(account: &FullAccount) -> OffsetDateTime {
    account
        .spending_keysets
        .keys()
        .filter_map(keyset_created_at)
        .min()
        .unwrap_or(account.common_fields.created_at)
}

/// Keyset IDs are ULIDs, so they carry the keyset's creation time.
fn keyset_created_at(id: &KeysetId) -> Option<OffsetDateTime> {
    let ulid = Ulid::from_str(id.to_string().rsplit(':').next()?).ok()?;
    Some(OffsetDateTime::from(ulid.datetime()))
}

fn attested_serial(keyset: &SpendingKeyset) -> Option<String> {
    match keyset {
        SpendingKeyset::PrivateMultiSig(k) => k
            .attested_hardware_serial
            .as_ref()
            .map(|serial| serial.serial().to_owned()),
        SpendingKeyset::LegacyMultiSig(_) => None,
    }
}

#[cfg(test)]
mod tests {
    use std::{collections::HashMap, thread::sleep, time::Duration};

    use account::service::tests::{create_private_spend_keyset, generate_test_authkeys};
    use analytics::routes::definitions::Action;
    use external_identifier::ExternalIdentifier;
    use time::macros::datetime;
    use types::{
        account::{
            bitcoin::Network,
            entities::{Account, AccountProperties, FullAccount, Touchpoint},
            identifiers::{AccountId, AuthKeysId, KeysetId, TouchpointId},
            keys::FullAccountAuthKeys,
            spending::{AttestedHardwareSerial, SpendingKeyset},
        },
        consent::Consent,
        notification::{NotificationCategory, NotificationChannel},
        recovery::{
            social::relationship::{
                RecoveryRelationship, RecoveryRelationshipConnectionFields, RecoveryRelationshipId,
                RecoveryRelationshipUnendorsed,
            },
            trusted_contacts::{TrustedContactInfo, TrustedContactRole},
        },
    };

    use ulid::Ulid;

    use super::{
        build_backfill_events, is_internal_email, onboarding_completion_times, BackfillSummary,
        BackfillWindow,
    };

    const WINDOW: BackfillWindow = BackfillWindow {
        start: datetime!(2026-07-13 00:00 UTC),
        end: datetime!(2026-08-14 00:00 UTC),
    };
    const IN_WINDOW: time::OffsetDateTime = datetime!(2026-07-20 15:30 UTC);
    const BEFORE_WINDOW: time::OffsetDateTime = datetime!(2026-07-12 23:59 UTC);

    fn keyset_with_serial(network: Network, serial: Option<&str>) -> SpendingKeyset {
        let SpendingKeyset::PrivateMultiSig(mut keyset) = create_private_spend_keyset(network)
        else {
            unreachable!("create_private_spend_keyset returns a private keyset");
        };
        keyset.attested_hardware_serial =
            serial.map(|s| AttestedHardwareSerial::Verified(s.into()));
        SpendingKeyset::PrivateMultiSig(keyset)
    }

    fn full_account(
        network: Network,
        created_at: time::OffsetDateTime,
        serial: Option<&str>,
    ) -> FullAccount {
        let mut account = FullAccount::new(
            AccountId::gen().unwrap(),
            KeysetId::new(Ulid::from_datetime(created_at.into())).unwrap(),
            AuthKeysId::gen().unwrap(),
            FullAccountAuthKeys::from(generate_test_authkeys()),
            keyset_with_serial(network, serial),
            AccountProperties::default(),
            false,
        );
        account.common_fields.created_at = created_at;
        account.common_fields.onboarding_complete = true;
        account
    }

    fn tos_acceptance(account: &FullAccount, created_at: time::OffsetDateTime) -> Consent {
        let consent = Consent::new_onboarding_tos_acceptance(&account.id, None);
        let mut common_fields = consent.get_common_fields().to_owned();
        common_fields.created_at = created_at;
        consent.with_common_fields(common_fields)
    }

    /// Onboarding completion times for accounts that completed onboarding when they were created.
    fn completed_on_creation(
        accounts: &[&FullAccount],
    ) -> HashMap<AccountId, time::OffsetDateTime> {
        accounts
            .iter()
            .map(|account| (account.id.clone(), account.common_fields.created_at))
            .collect()
    }

    fn relationship(
        customer: &FullAccount,
        created_at: time::OffsetDateTime,
        roles: Vec<TrustedContactRole>,
    ) -> RecoveryRelationship {
        let invitation = RecoveryRelationship::new_invitation(
            &RecoveryRelationshipId::gen().unwrap(),
            &customer.id,
            &TrustedContactInfo::new("alias".to_string(), roles).unwrap(),
            "pake",
            "code",
            20,
            &created_at,
        );
        let mut common_fields = invitation.common_fields().to_owned();
        common_fields.created_at = created_at;
        invitation.with_common_fields(&common_fields)
    }

    /// A relationship whose invitation the contact accepted.
    fn accepted_relationship(
        customer: &FullAccount,
        created_at: time::OffsetDateTime,
        roles: Vec<TrustedContactRole>,
    ) -> RecoveryRelationship {
        let common_fields = relationship(customer, created_at, roles)
            .common_fields()
            .to_owned();
        RecoveryRelationship::Unendorsed(RecoveryRelationshipUnendorsed {
            common_fields,
            connection_fields: RecoveryRelationshipConnectionFields {
                customer_alias: "customer".to_string(),
                trusted_contact_account_id: AccountId::gen().unwrap(),
            },
            sealed_delegated_decryption_pubkey: String::new(),
            trusted_contact_enrollment_pake_pubkey: String::new(),
            enrollment_pake_confirmation: String::new(),
            protected_customer_enrollment_pake_pubkey: String::new(),
        })
    }

    #[test]
    fn backfills_accounts_that_completed_onboarding_in_window() {
        // Set up before the window, finished onboarding during it
        let account = full_account(Network::BitcoinMain, BEFORE_WINDOW, Some("W1A-SERIAL"));
        let completed_at = HashMap::from([(account.id.clone(), IN_WINDOW)]);

        let (events, summary) = build_backfill_events(
            &[Account::Full(account.clone())],
            &completed_at,
            &[],
            WINDOW,
        )
        .unwrap();

        assert_eq!(
            summary,
            BackfillSummary {
                accounts_created: 1,
                ..Default::default()
            }
        );
        assert_eq!(events.len(), 1);
        let event = &events[0];
        let backfill_id = format!("backfill-{}", account.id);
        assert_eq!(event.action, i32::from(Action::AppAccountCreated));
        assert_eq!(event.account_id, account.id.to_string());
        assert_eq!(event.app_device_id, backfill_id);
        assert_eq!(event.app_installation_id, backfill_id);
        assert_eq!(event.event_time, "2026-07-20T15:30:00Z");
        assert_eq!(event.screen_id, "");
        assert_eq!(event.hw_info.as_ref().unwrap().serial_number, "W1A-SERIAL");
        assert_eq!(
            event.platform_info.as_ref().unwrap().app_id,
            "world.bitkey.app"
        );
    }

    #[test]
    fn skips_accounts_outside_window_test_internal_and_non_mainnet() {
        let before = full_account(Network::BitcoinMain, BEFORE_WINDOW, Some("A"));
        let on_end = full_account(Network::BitcoinMain, WINDOW.end, Some("B"));
        let signet = full_account(Network::BitcoinSignet, IN_WINDOW, Some("C"));
        let mut test_account = full_account(Network::BitcoinMain, IN_WINDOW, Some("D"));
        test_account.common_fields.properties.is_test_account = true;
        let mut internal = full_account(Network::BitcoinMain, IN_WINDOW, Some("E"));
        internal
            .common_fields
            .touchpoints
            .push(Touchpoint::new_email(
                TouchpointId::gen().unwrap(),
                "someone@block.xyz".to_string(),
                true,
            ));

        let completed_at =
            completed_on_creation(&[&before, &on_end, &signet, &test_account, &internal]);
        let accounts = [before, on_end, signet, test_account, internal].map(Account::Full);
        let (events, summary) =
            build_backfill_events(&accounts, &completed_at, &[], WINDOW).unwrap();

        assert!(events.is_empty());
        assert_eq!(summary, BackfillSummary::default());
    }

    #[test]
    fn matches_internal_email_domains_exactly_ignoring_case() {
        for internal in [
            "someone@block.xyz",
            "Someone@Block.XYZ",
            "someone@corp.squareup.com",
            "someone@bitkey.build",
            "integration-test@wallet.build",
        ] {
            assert!(is_internal_email(internal), "{internal}");
        }
        for customer in [
            "someone@notblock.xyz",
            "block.xyz@example.com",
            "someone@block.xyz.example.com",
            "someone@wallet.build",
            "not-an-address",
        ] {
            assert!(!is_internal_email(customer), "{customer}");
        }
    }

    #[test]
    fn skips_abandoned_and_old_setups_and_counts_onboarded_accounts_without_a_completion_time() {
        let mut abandoned = full_account(Network::BitcoinMain, IN_WINDOW, Some("A"));
        abandoned.common_fields.onboarding_complete = false;
        let no_record = full_account(Network::BitcoinMain, IN_WINDOW, Some("B"));
        let old_no_record =
            full_account(Network::BitcoinMain, datetime!(2024-01-01 00:00 UTC), None);
        // Set up before ToS acceptances were recorded; its first one came from a later restore
        let old_restored =
            full_account(Network::BitcoinMain, datetime!(2024-01-01 00:00 UTC), None);
        let mut completed_at = completed_on_creation(&[&abandoned]);
        completed_at.insert(old_restored.id.clone(), IN_WINDOW);

        let (events, summary) = build_backfill_events(
            &[abandoned, no_record, old_no_record, old_restored].map(Account::Full),
            &completed_at,
            &[],
            WINDOW,
        )
        .unwrap();

        assert!(events.is_empty());
        assert_eq!(
            summary,
            BackfillSummary {
                onboarded_accounts_without_completion_time: 1,
                ..Default::default()
            }
        );
    }

    #[test]
    fn completion_time_is_the_earliest_tos_acceptance() {
        let account = full_account(Network::BitcoinMain, BEFORE_WINDOW, None);
        let other = full_account(Network::BitcoinMain, BEFORE_WINDOW, None);
        let consents = [
            tos_acceptance(&account, IN_WINDOW),
            tos_acceptance(&account, BEFORE_WINDOW),
            tos_acceptance(&other, IN_WINDOW),
            Consent::new_notification_opt_in(
                &other.id,
                None,
                NotificationCategory::AccountSecurity,
                NotificationChannel::Email,
            ),
        ];

        assert_eq!(
            onboarding_completion_times(&consents),
            HashMap::from([(account.id, BEFORE_WINDOW), (other.id, IN_WINDOW)])
        );
    }

    #[test]
    fn uses_serial_from_oldest_keyset_and_counts_missing_serials() {
        let mut replaced_hardware = full_account(Network::BitcoinMain, IN_WINDOW, Some("ORIGINAL"));
        // Keyset ids are ULIDs; make sure the replacement keyset sorts after the original
        sleep(Duration::from_millis(2));
        let replacement_keyset_id = KeysetId::gen().unwrap();
        replaced_hardware.spending_keysets.insert(
            replacement_keyset_id.clone(),
            keyset_with_serial(Network::BitcoinMain, Some("REPLACEMENT")),
        );
        replaced_hardware.active_keyset_id = replacement_keyset_id;
        // The original keyset has no serial, so a later replacement's serial isn't used
        let mut no_serial = full_account(Network::BitcoinMain, IN_WINDOW, None);
        no_serial.spending_keysets.insert(
            KeysetId::gen().unwrap(),
            keyset_with_serial(Network::BitcoinMain, Some("LATER")),
        );
        let completed_at = completed_on_creation(&[&replaced_hardware, &no_serial]);

        let (events, summary) = build_backfill_events(
            &[Account::Full(replaced_hardware), Account::Full(no_serial)],
            &completed_at,
            &[],
            WINDOW,
        )
        .unwrap();

        assert_eq!(summary.accounts_created, 2);
        assert_eq!(summary.accounts_created_without_serial, 1);
        let serials: Vec<_> = events
            .iter()
            .map(|e| e.hw_info.as_ref().unwrap().serial_number.as_str())
            .collect();
        assert_eq!(serials, vec!["ORIGINAL", ""]);
    }

    #[test]
    fn backfills_accepted_relationships_once_per_role_for_customer_accounts() {
        let customer = full_account(Network::BitcoinMain, BEFORE_WINDOW, Some("A"));
        let mut test_customer = full_account(Network::BitcoinMain, BEFORE_WINDOW, Some("B"));
        test_customer.common_fields.properties.is_test_account = true;

        let both_roles = accepted_relationship(
            &customer,
            IN_WINDOW,
            vec![
                TrustedContactRole::SocialRecoveryContact,
                TrustedContactRole::Beneficiary,
            ],
        );
        let outside_window = accepted_relationship(
            &customer,
            BEFORE_WINDOW,
            vec![TrustedContactRole::SocialRecoveryContact],
        );
        let not_accepted = relationship(
            &customer,
            IN_WINDOW,
            vec![TrustedContactRole::SocialRecoveryContact],
        );
        let for_test_customer = accepted_relationship(
            &test_customer,
            IN_WINDOW,
            vec![TrustedContactRole::Beneficiary],
        );

        let (events, summary) = build_backfill_events(
            &[
                Account::Full(customer.clone()),
                Account::Full(test_customer),
            ],
            &HashMap::new(),
            &[both_roles, outside_window, not_accepted, for_test_customer],
            WINDOW,
        )
        .unwrap();

        assert_eq!(
            summary,
            BackfillSummary {
                recovery_contacts_added: 1,
                beneficiaries_added: 1,
                invitations_not_accepted: 1,
                ..Default::default()
            }
        );
        let screen_ids: Vec<_> = events.iter().map(|e| e.screen_id.as_str()).collect();
        assert_eq!(
            screen_ids,
            vec![
                "TC_ENROLLMENT_INVITE_SENT",
                "TC_BENEFICIARY_ENROLLMENT_INVITE_SENT"
            ]
        );
        for event in &events {
            assert_eq!(event.action, i32::from(Action::AppScreenImpression));
            assert_eq!(event.account_id, customer.id.to_string());
            assert_eq!(event.app_device_id, format!("backfill-{}", customer.id));
            assert_eq!(event.event_time, "2026-07-20T15:30:00Z");
            assert_eq!(event.hw_info.as_ref().unwrap().serial_number, "A");
        }
    }

    #[test]
    fn uses_the_serial_of_the_keyset_active_when_each_invitation_was_sent() {
        let mut customer = full_account(Network::BitcoinMain, BEFORE_WINDOW, Some("ORIGINAL"));
        let replaced_at = datetime!(2026-07-16 00:00 UTC);
        let replacement_keyset_id = KeysetId::new(Ulid::from_datetime(replaced_at.into())).unwrap();
        customer.spending_keysets.insert(
            replacement_keyset_id.clone(),
            keyset_with_serial(Network::BitcoinMain, Some("REPLACEMENT")),
        );
        customer.active_keyset_id = replacement_keyset_id;
        let mut no_serial_customer = full_account(Network::BitcoinMain, BEFORE_WINDOW, Some("A"));
        let unattested_keyset_id = KeysetId::new(Ulid::from_datetime(replaced_at.into())).unwrap();
        no_serial_customer.spending_keysets.insert(
            unattested_keyset_id.clone(),
            keyset_with_serial(Network::BitcoinMain, None),
        );
        no_serial_customer.active_keyset_id = unattested_keyset_id;
        // A keyset created before the invitation but never rotated to active might not have been
        // in use when it was sent, so neither serial is known
        let mut never_activated_customer =
            full_account(Network::BitcoinMain, BEFORE_WINDOW, Some("B"));
        never_activated_customer.spending_keysets.insert(
            KeysetId::new(Ulid::from_datetime(replaced_at.into())).unwrap(),
            keyset_with_serial(Network::BitcoinMain, Some("NEVER-ACTIVE")),
        );

        let contact = vec![TrustedContactRole::SocialRecoveryContact];
        let (events, _) = build_backfill_events(
            &[
                Account::Full(customer.clone()),
                Account::Full(no_serial_customer.clone()),
                Account::Full(never_activated_customer.clone()),
            ],
            &HashMap::new(),
            &[
                accepted_relationship(&customer, datetime!(2026-07-14 00:00 UTC), contact.clone()),
                accepted_relationship(&customer, IN_WINDOW, contact.clone()),
                accepted_relationship(&no_serial_customer, IN_WINDOW, contact.clone()),
                accepted_relationship(&never_activated_customer, IN_WINDOW, contact),
            ],
            WINDOW,
        )
        .unwrap();

        let serials: Vec<_> = events
            .iter()
            .map(|e| e.hw_info.as_ref().unwrap().serial_number.as_str())
            .collect();
        assert_eq!(serials, vec!["ORIGINAL", "REPLACEMENT", "", ""]);
    }
}
