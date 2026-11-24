use crate::electrum::electrum_config;
use std::time::Duration;

#[test]
fn electrum_config_defaults_match_electrum_client_defaults() {
    let config = electrum_config(None, None, None, true);

    assert!(config.timeout().is_none());
    assert_eq!(config.retry(), 1);
    assert!(config.validate_domain());
    assert!(config.socks5().is_none());
}

#[test]
fn electrum_config_carries_timeout_and_retry() {
    let config = electrum_config(None, Some(5), Some(5), true);

    assert_eq!(config.timeout(), Some(Duration::from_secs(5)));
    assert_eq!(config.retry(), 5);
    assert!(config.validate_domain());
}

#[test]
fn electrum_config_carries_socks5_and_validate_domain() {
    let config = electrum_config(Some("127.0.0.1:9050".to_string()), Some(10), None, false);

    assert_eq!(config.timeout(), Some(Duration::from_secs(10)));
    assert_eq!(config.retry(), 1);
    assert!(!config.validate_domain());
    assert!(config.socks5().is_some());
}
