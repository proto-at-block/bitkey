use base64::{engine::general_purpose::STANDARD as BASE64, Engine as _};
use reqwest::Client;
use sha2::{Digest, Sha256};
use tracing::instrument;

use crate::destination::Destination;
use crate::errors::AnalyticsError;
use crate::routes::definitions::{Action, ActionServer, Event, EventBundle, ServerEvent};

const AUTH_HEADER: &str = "Authorization";
const AUTH_TYPE: &str = "Basic ";
const BATCH_API_URI: &str = "/v1/batch";
const EVENT_TYPE: &str = "track";

/// Prefix for the `app_device_id` and `app_installation_id` of app events re-sent by the server
/// to fill analytics gaps. The server doesn't know a customer's real device, so these IDs are
/// synthetic, one per account, and the prefix makes the rows easy to find in the warehouse.
pub const BACKFILL_ID_PREFIX: &str = "backfill-";

#[derive(Clone, Debug)]
pub struct SegmentTracker {
    pub api_key: String,
    pub api_url: String,
}

impl Destination for SegmentTracker {
    async fn track(&self, events: EventBundle) -> Result<(), AnalyticsError> {
        let segment_track_event_bundle = translate_events(events);
        send_batch(
            segment_track_event_bundle,
            self.api_key.to_owned(),
            self.api_url.to_owned(),
            false,
        )
        .await
    }
}

impl SegmentTracker {
    /// Like [`Destination::track`], but also fails if the API responds with a non-2xx status.
    pub async fn track_checked(&self, events: EventBundle) -> Result<(), AnalyticsError> {
        let segment_track_event_bundle = translate_events(events);
        send_batch(
            segment_track_event_bundle,
            self.api_key.to_owned(),
            self.api_url.to_owned(),
            true,
        )
        .await
    }
}

#[derive(Debug, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SegmentTrackEventBundle {
    batch: Vec<SegmentTrackEvent>,
}

#[derive(Debug, serde::Serialize, serde::Deserialize, PartialEq)]
#[serde(untagged)]
enum SegmentProperties {
    Event(Event),
    ServerEvent(ServerEvent),
}

#[derive(Debug, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SegmentTrackEvent {
    user_id: String,
    event: String,
    properties: SegmentProperties,
    timestamp: String,
    #[serde(rename = "type")]
    event_type: String,
    /// The API generates one when absent. Set for backfilled events so a re-run is de-duplicated.
    #[serde(skip_serializing_if = "Option::is_none")]
    message_id: Option<String>,
}

/*
Translates Event objects to Batch object of Track Segment objects specified in:
https://segment.com/docs/connections/sources/catalog/libraries/server/http-api/#batch
 */
fn translate_events(bundle: EventBundle) -> SegmentTrackEventBundle {
    let segment_track_events: Vec<SegmentTrackEvent> = bundle
        .events
        .into_iter()
        .map(|e| {
            let properties = SegmentProperties::Event(e.clone());
            let action = Action::try_from(e.action).unwrap_or(Action::Unspecified);
            let message_id = backfill_message_id(action, &e);
            SegmentTrackEvent {
                user_id: e.app_device_id,
                event: Action::as_str_name(&action).to_owned(),
                properties,
                timestamp: e.event_time,
                event_type: String::from(EVENT_TYPE),
                message_id,
            }
        })
        .collect();
    let server_events: Vec<SegmentTrackEvent> = bundle
        .server_events
        .into_iter()
        .map(|e| {
            let properties = SegmentProperties::ServerEvent(e.clone());
            let action = ActionServer::try_from(e.action).unwrap_or(ActionServer::Unspecified);
            SegmentTrackEvent {
                user_id: e.account_id,
                event: ActionServer::as_str_name(&action).to_owned(),
                properties,
                timestamp: e.event_time,
                event_type: String::from(EVENT_TYPE),
                message_id: None,
            }
        })
        .collect();

    let mut batch = segment_track_events;
    batch.extend(server_events);
    SegmentTrackEventBundle { batch }
}

/// One ID per backfilled event. The API drops a repeated `messageId` it received in about the
/// last 24 hours, so re-sending a window within a day doesn't create a second row; after that it
/// does, with the same `ID`, so the rows can still be merged downstream.
/// An account's backfilled events share a device ID, so the screen and original time tell them
/// apart. Together those exceed the API's 100-character `messageId` limit, so the ID is their
/// SHA-256 hash.
fn backfill_message_id(action: Action, event: &Event) -> Option<String> {
    event
        .app_device_id
        .starts_with(BACKFILL_ID_PREFIX)
        .then(|| {
            let parts = [
                event.app_device_id.as_str(),
                action.as_str_name(),
                &event.screen_id,
                &event.event_time,
            ];
            let digest = Sha256::digest(parts.join("\n"));
            format!("{BACKFILL_ID_PREFIX}{}", hex::encode(digest))
        })
}

#[instrument(level = "error", skip(bundle, api_key))]
async fn send_batch(
    bundle: SegmentTrackEventBundle,
    api_key: String,
    api_url: String,
    require_success: bool,
) -> Result<(), AnalyticsError> {
    let client = Client::new();
    let request_body = serde_json::to_string(&bundle)
        .map_err(|e| AnalyticsError::InvalidEvent(format!("Error deserializing events: {e}")))?;
    let auth_header_value = api_key_to_auth_header(api_key);
    let response = client
        .post(api_url + BATCH_API_URI)
        .header(AUTH_HEADER, auth_header_value)
        .body(request_body)
        .send()
        .await
        .map_err(|e| {
            AnalyticsError::DestinationError(format!("Error sending events to Segment: {e}"))
        })?;
    if require_success {
        response.error_for_status().map_err(|e| {
            AnalyticsError::DestinationError(format!("Analytics API rejected events: {e}"))
        })?;
    }
    Ok(())
}

fn api_key_to_auth_header(api_key: String) -> String {
    String::from(AUTH_TYPE) + BASE64.encode(api_key).as_str()
}

#[cfg(test)]
mod local_analytics_segment_tracker_test {

    use crate::{
        destination::segment_tracker::{
            api_key_to_auth_header, translate_events, SegmentProperties, BACKFILL_ID_PREFIX,
        },
        routes::definitions::{
            Action, ActionServer, Event, EventBundle, HardwareBatteryInfo, ServerEvent,
        },
    };

    #[test]
    fn test_translate_event_bundle() {
        let event_bundle = EventBundle {
            events: vec![Event {
                event_time: String::from("test-time"),
                action: 0,
                account_id: String::from("test-account-id"),
                app_device_id: String::from("test-app-device-id"),
                app_installation_id: String::from("test-app-installation-id"),
                keyset_id: String::from("test-keyset-id"),
                session_id: String::from("test-session-id"),
                country: String::from("test-country"),
                locale_currency: String::from("test-locale-currency"),
                platform_info: None,
                hw_info: None,
                screen_id: String::from("test-screen-id"),
                fiat_currency_preference: String::from("test-fiat-currency-preference"),
                bitcoin_display_preference: String::from("test-bitcoin-display-preference"),
                counter_id: String::from("counter_id"),
                counter_count: 0,
                fingerprint_scan_stats: None,
                hardware_battery_info: None,
            }],
            server_events: vec![],
        };

        let segment_event_bundle = translate_events(event_bundle.clone());

        assert_eq!(segment_event_bundle.batch.len(), event_bundle.events.len());
        assert_eq!(
            segment_event_bundle.batch[0].properties,
            SegmentProperties::Event(event_bundle.events[0].clone())
        );
        assert_eq!(
            segment_event_bundle.batch[0].event,
            Action::as_str_name(&Action::Unspecified)
        );
        assert_eq!(
            segment_event_bundle.batch[0].timestamp,
            event_bundle.events[0].event_time
        );
    }

    #[test]
    fn test_translate_hardware_battery_info_event() {
        let event_bundle = EventBundle {
            events: vec![Event {
                action: Action::HwBatteryInfo as i32,
                hardware_battery_info: Some(HardwareBatteryInfo {
                    battery_level: 37.0,
                    voltage_mv: 3700,
                    current_ma: -12,
                    cycle_count: 4.5,
                    hw_serial_number: String::from("test-serial"),
                    firmware_version: String::from("1.0.0"),
                }),
                ..Default::default()
            }],
            server_events: vec![],
        };

        let segment_event_bundle = translate_events(event_bundle);

        assert_eq!(
            segment_event_bundle.batch[0].event,
            Action::as_str_name(&Action::HwBatteryInfo)
        );
        let serialized = serde_json::to_value(&segment_event_bundle.batch[0].properties).unwrap();
        let battery = &serialized["hardwareBatteryInfo"];
        assert_eq!(battery["batteryLevel"], 37.0);
        assert_eq!(battery["voltageMv"], 3700);
        assert_eq!(battery["currentMa"], -12);
        assert_eq!(battery["cycleCount"], 4.5);
        assert_eq!(battery["hwSerialNumber"], "test-serial");
        assert_eq!(battery["firmwareVersion"], "1.0.0");
    }

    #[test]
    fn test_translate_server_event_bundle() {
        let event_bundle = EventBundle {
            events: vec![],
            server_events: vec![ServerEvent {
                event_time: String::from("test-time"),
                action: 0,
                account_id: String::from("test-account-id"),
                inheritance_info: None,
            }],
        };

        let segment_event_bundle = translate_events(event_bundle.clone());

        assert_eq!(
            segment_event_bundle.batch.len(),
            event_bundle.server_events.len()
        );
        assert_eq!(
            segment_event_bundle.batch[0].properties,
            SegmentProperties::ServerEvent(event_bundle.server_events[0].clone())
        );
        assert_eq!(
            segment_event_bundle.batch[0].event,
            ActionServer::as_str_name(&ActionServer::Unspecified)
        );
        assert_eq!(
            segment_event_bundle.batch[0].timestamp,
            event_bundle.server_events[0].event_time
        );
    }

    #[test]
    fn test_api_key_to_auth_header() {
        assert_eq!(
            api_key_to_auth_header(String::from("abc123:")),
            "Basic YWJjMTIzOg=="
        )
    }

    #[test]
    fn test_only_backfilled_events_get_stable_message_ids() {
        // A real account ID and a time with nanoseconds, the longest the app sends.
        let backfill_device_id =
            format!("{BACKFILL_ID_PREFIX}urn:wallet-account:01K0P5V7Q3M2J8X4R6T9W1Y3Z5");
        let event = |app_device_id: &str, action: Action, screen_id: &str| Event {
            event_time: String::from("2026-07-20T12:00:00.123456789Z"),
            action: action.into(),
            app_device_id: app_device_id.to_owned(),
            screen_id: screen_id.to_owned(),
            ..Default::default()
        };
        let events = vec![
            event(&backfill_device_id, Action::AppAccountCreated, ""),
            event(
                &backfill_device_id,
                Action::AppScreenImpression,
                "TC_BENEFICIARY_ENROLLMENT_INVITE_SENT",
            ),
            event("real-device-id", Action::AppAccountCreated, ""),
        ];
        let message_ids = |events: Vec<Event>| -> Vec<Option<String>> {
            translate_events(EventBundle {
                events,
                server_events: vec![],
            })
            .batch
            .into_iter()
            .map(|e| e.message_id)
            .collect()
        };

        let first_run = message_ids(events.clone());
        let [Some(account_created), Some(invite_sent), None] = first_run.as_slice() else {
            panic!("only backfilled events should get a message ID");
        };
        assert_ne!(account_created, invite_sent);
        for id in [account_created, invite_sent] {
            assert!(id.starts_with(BACKFILL_ID_PREFIX));
            assert!(
                id.len() <= 100,
                "messageId is limited to 100 characters, got {}",
                id.len()
            );
        }
        assert_eq!(message_ids(events), first_run);
    }
}
