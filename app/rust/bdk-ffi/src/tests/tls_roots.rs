//! Electrum TLS connections trust exactly `webpki_roots::TLS_SERVER_ROOTS` (see electrum-client's
//! `RawClient::new_ssl_from_stream`), so these tests pin what that bundle may contain.

/// Anchors that terminate the compromised eMudhra G3 hierarchy
/// (https://bugzilla.mozilla.org/show_bug.cgi?id=2083449): the G3 roots and Sectigo's AAA
/// Certificate Services, which cross-signed the affected G3 intermediates. C1 and C3 shipped beside
/// them in older bundles and were removed upstream at the same time.
const DISTRUSTED_ANCHOR_NAMES: &[&str] = &[
    "emSign ECC Root CA - G3",
    "emSign Root TLS CA - G3",
    "emSign ECC Root CA - C3",
    "emSign Root CA - C1",
    "AAA Certificate Services",
];

fn anchors_with_subject_containing(name: &str) -> Vec<&'static [u8]> {
    webpki_roots::TLS_SERVER_ROOTS
        .iter()
        .map(|anchor| anchor.subject.as_ref())
        .filter(|subject| subject.windows(name.len()).any(|w| w == name.as_bytes()))
        .collect()
}

#[test]
fn test_electrum_roots_exclude_distrusted_anchors() {
    for name in DISTRUSTED_ANCHOR_NAMES {
        assert!(
            anchors_with_subject_containing(name).is_empty(),
            "Electrum TLS root store must not trust {}",
            name
        );
    }
}

#[test]
fn test_electrum_roots_only_trust_reviewed_emudhra_anchor() {
    // Mozilla kept emSign Root CA - G1 when it removed G3. Any change to the eMudhra anchors in a
    // future webpki-roots update should be reviewed against the incident before shipping.
    let emudhra = anchors_with_subject_containing("eMudhra");
    let g1 = anchors_with_subject_containing("emSign Root CA - G1");
    assert_eq!(
        emudhra.len(),
        1,
        "unexpected eMudhra anchors in Electrum TLS root store"
    );
    assert_eq!(emudhra, g1);
}
