# Change commitment integration acceptance

Owner: Bitkey Wallet engineering and security reviewers

Last reviewed: 2026-11-02

Tracking: [BKW-2555](https://linear.app/squareup/issue/BKW-2555), supplying
[BKW-2556](https://linear.app/squareup/issue/BKW-2556) rollout evidence

This is the evidence ledger for the integrated implementation. The
[enforcement contract](README.md) remains the source of truth for rollout settings
and policy. Host tests do **not** close the physical-device or live-signing rows
below. Do not enable production enforcement on the strength of host results alone.

## Builds under assessment

| Component | Revision |
|---|---|
| Main integration base, including merged app send / bounded renewal | `1cc826181b62720416ac4e9549acbd26ba83eaca` ([#27516](https://github.com/squareup/wallet/pull/27516)) |
| App enrollment, merged | `0aaf368af0c3ef366aa188cf45efeb8e93839a93` ([#27729](https://github.com/squareup/wallet/pull/27729)) |
| Server enforcement, merged | `9625b6d0ba4fdfbbd22f66aff3c2a0e8528a268b` ([#27679](https://github.com/squareup/wallet/pull/27679)) |
| W3 confirmed command, merged | `02d5d436f94242b581675e1df9402b9a8078f578` ([#27650](https://github.com/squareup/wallet/pull/27650)) |
| App send branch revision used for the October 29 host run, before squash merge | `803fd41c4d95def14983e510f98cabe5dc71fdda` |
| Independent repair-signing fix | [#27357](https://github.com/squareup/wallet/pull/27357), **OPEN**, head `9cf32633b302ece77e98703fe37246e4a92f0b12`; **not included** in the main integration base |

The repair-signing fix must be present in the actual firmware images used for
security acceptance. Its ticket or PR status alone is not evidence that a device
contains the fix. This integration PR does not recreate that change.

## Host test boundaries

The server cross-layer suite lives in
[`change_commitment_integration_tests/cross_layer.rs`](../../../server/src/tests/change_commitment_integration_tests/cross_layer.rs).
It calls the **actual app Rust proof encoder** as a test-only dependency and uses
the same independently generated [vectors](../../../../../../core/crypto/tests/fixtures/change_commitment.json)
consumed by core, app and firmware component tests. The suite does not copy the
app's proof encoder into the server.

Registration uses the real HTTP router, W1 key proofs or W3 action-proof signature
verification, conditional account persistence, and the keyset GET response. Test
accounts contain the vectors' public spending keys. Hardware authentication keys
are generated in the host test; no physical fingerprint approval or screen
confirmation occurs.

Policy requests contain synthetic owned funding inputs, final subtype-0 tweaks,
change scripts and real app-generated subtype-1 proof bytes. These are unsigned
policy fixtures, not funded chain transactions. The staged/cutover preflight case
also uses a no-input/no-change fixture. Valid requests traverse the production
signing strategy and its ordinary spending rules. A local HTTP **WSM sentinel**
checks the exact serialized PSBT request and returns a deliberate signing failure.
No successful WSM signature or broadcast is claimed. Rejected proofs are checked
against DynamoDB records, the signed-response cache and zero WSM calls.

The app host integration suite uses the real native proof/tweak, registration,
SAP/auth-signature and final Mobile Pay signing services. HTTP, device and storage
boundaries are fakes. Its reconstructed fee-bump PSBT fixture validates proof
attachment on the final transaction; it does not add a Mobile Pay fee-bump UI or
exercise the live BDK allocator. The product fee-bump UI remains hardware-backed.

## Automated acceptance matrix

| Scenario | Evidence / boundary |
|---|---|
| Exact root, proof bytes and scripts across zero/nonzero start, recovered hardware account, odd tree, multibyte position and maximum normal index | `w1_and_w3_registration_metadata_restore_and_app_proofs_reach_wsm`; all five shared vectors run through actual app encoding, authenticated registration, metadata GET and server policy for both hardware types |
| W1 and W3 registration, server metadata restoration, both range endpoints and multiple change outputs | `w1_and_w3_registration_metadata_restore_and_app_proofs_reach_wsm`; real authenticated router/persistence/GET and exact PSBT at the WSM sentinel |
| Missing, malformed, moved or swapped proof; forged/mixed app, hardware and server tweak roles | `app_proof_mutations_reject_before_records_cache_or_wsm`; signing HTTP errors and production strategy reject before even creating daily records |
| Root replacement, old-root proof despite an existing success-cache entry, fresh proof after replacement | `replacement_rejects_cached_old_proof_and_cannot_raise_global_m`; authoritative metadata controls acceptance before cache access |
| Inclusive M and M+1, including replacement wholly above M | Same replacement test; M reaches the next policy rule and M+1 returns the unchanged server constant. Registration accepts both windows; app has no M preflight |
| Missing/malformed flag, staged/cutover behavior and explicit-false kill switch | `signing_factory_obeys_staged_cutover_and_explicit_kill_switch`; exercises the factory, not just the flag resolver |
| Ordinary inactive/outflow limits, mismatched scripts and wrong-keyset proof context | `valid_app_proofs_do_not_bypass_inactive_or_outflow_limits`; script mismatch is charged as outflow, wrong-keyset proof rejects, WSM sentinel sees zero requests |
| W3 action/path/body/nonce/token binding, both factors, concurrent replacement, transaction rollback, cached retry cannot restore old root | Existing tests in [`change_commitment_integration_tests.rs`](../../../server/src/tests/change_commitment_integration_tests.rs); reused without duplicating their component cases |
| Private setup and signing errors before records/cache; legacy setup unchanged | Existing [`change_commitment_enforcement_tests.rs`](../../../server/src/tests/change_commitment_enforcement_tests.rs) |
| Script mismatch stays ordinary outflow; changed key context fails; all outputs checked; bounded protocol-domain verification | Existing [`change_commitment_rule/tests.rs`](../../src/spend_rules/change_commitment_rule/tests.rs) |
| App orchestration: W1/W3 authorization, restored metadata/cache loss, replacement/lost response/cached POST, partial signatures and grant preservation, final-PSBT reconstruction, terminal ceiling after refresh, cancellation, root mismatch | [App JVM integration suite](../../../../../../app/domain/mobile-pay/impl/src/jvmIntegrationTest/kotlin/build/wallet/changecommitment/ChangeCommitmentSigningIntegrationTests.kt); **21 passed**, with fakes at HTTP, device and storage boundaries |

Run from the repository root with the normal local DynamoDB sidecar available:

```sh
. bin/activate-hermit
cd server
RUST_MIN_STACK=4194304 ROCKET_CONFIG=src/api/Rocket.toml \
  cargo test --locked -p server --lib change_commitment_ -- --test-threads=1
cargo test --locked -p mobile_pay --features bdk_utils/test-helpers \
  change_commitment -- --test-threads=1
```

Use `--offline` only when the Hermit Cargo cache is already populated. The server
workspace pins Rust 1.91.1. These filters intentionally avoid unrelated tests that
require a running real WSM or external chain access.

Historical local server results on 2026-10-28, using Rust 1.91.1, the then-current
main integration base `f9f7befc7077eb19109cee100bd0f421bc69d2df` and app send revision
`2b842a5df4f5daa3b0907005208547d6a55aac7c`, plus this PR's test sources. The October 29
app-only fixes and October 30 / November 2 container build-input fixes did not
change the covered Mobile Pay implementation or server test sources. These are
dated host results, not new runs against the current integration base:

| Command filter | Result |
|---|---|
| `server --lib change_commitment_` | **14 passed**, 0 failed: five new cross-layer scenarios and nine existing registration/enforcement scenarios; 6.05 seconds test execution |
| `mobile_pay --features bdk_utils/test-helpers change_commitment` | **12 passed**, 0 failed; 0.15 seconds test execution |

Both runs used `--locked`; the server suite used an isolated in-memory local
DynamoDB sidecar. The standalone `mobile_pay` test target needs the existing `bdk_utils/test-helpers`
feature; without it the unrelated shared test helper does not compile. No
production feature or dependency version was changed to run these checks. The
WSM-sentinel cases remain host boundary evidence.

Run the app integration suite from `app/`:

```sh
. bin/activate-hermit
bin/ai-gradle :domain:mobile-pay-impl:jvmIntegrationTest \
  --tests '*.ChangeCommitmentSigningIntegrationTests'
```

The historical app suite run on 2026-10-29 used the pre-merge app branch revision
recorded above: **21 tests, 0 skipped, 0 failures, 0 errors**, with 1.488 seconds of
test execution.

The app suite was rerun on 2026-11-02 against integration base `1cc8261` plus this
PR's test sources, including the independent server-fixture cache and lint fixes:
**21 tests, 0 skipped, 0 failures, 0 errors**, with 1.905 seconds of test
execution. Counts were verified from the generated JUnit XML. The affected
`detektJvmIntegrationTestSourceSet` task also passed. The current harness uses
separate `ChangeCommitmentService` instances for the app, simulated server metadata
and simulated device, with independent cache resets. Server fixture generation
does not prewarm the app cache. Dormant recovery cases include the initial
unproved request and typed rejection, verifying at most two logical signing attempts and one registration.
The HTTP boundary is faked here: physical transport retries and authentication
refresh/resend retain the ordinary client's behavior and are covered by its tests.
App routing through the independent
`mobile-change-commitment-signing` flag is covered in the parent PR's service tests;
this suite invokes the coordinator directly. This is host integration evidence; the physical and live-service rows
below remain open.

## Remaining physical and live-service evidence

All rows in this table are **pending**. Record exact app, CORE, UXC and WSM build
identifiers, environment/flag resolution, operator and date, sanitized logs and
observed results when performed. Do not record a pass based on mocks or source
inspection.

| Required exercise | Acceptance evidence |
|---|---|
| W1 fresh enrollment and replacement | Real NFC operation and both-factor registration, interrupted NFC and cancellation, successful retry, legitimate Mobile Pay co-sign and broadcast |
| W3 fresh enrollment and replacement | Actual enabled CORE + UXC builds, semantic approval and progress UI, persistence/restart, NFC interruption and retry; returned range/root agrees across app/device/server |
| Same-keyset restoration and new-keyset recovery | Restore authoritative metadata and rebuild proofs without an unnecessary hardware prompt; a different keyset enrolls separately and cannot reuse prior material |
| Live server/WSM signing and ordinary limits | Legitimate finalized app-signed PSBT co-signs, fee/outflow accounting is unchanged, rejected variants produce no successful co-sign or spending entry; both range edges and multiple outputs |
| Pending send during root replacement | Rebuild against latest metadata or perform bounded renewal; stale proof cannot be rescued by a cached registration response or signed-response cache |
| Ceiling and remediation | Actual M accepted and M+1 rejected after replacement; unchanged `maxChangeIndex`; app treats ceiling as terminal even after metadata refresh, without a registration loop |
| Alternative authorization commands | On images containing the separately tracked repair fix, generic SAP and repair-signing paths cannot obtain the target commitment authorization; legitimate repair still works |
| Staged rollout and cutover failure | Verify account-targeted enforcement, absent/malformed flag behavior, explicit-false kill switch, field-preserving account writers and rollback images |

The accepted W1 blind-tap limitation remains: a compromised app can misrepresent
registration details to a screenless device. W3 acceptance assumes genuine
registered authentication keys and intact persisted keyset/descriptor material.
Auth-key attestation and descriptor/chaincode integrity are parallel work, not
additional deliverables silently introduced by this PR.

The security claim is an authenticated change index bounded by the global
server-only M under those anchor assumptions. It does not claim that current
recovery discovers every index through M. Keep signing, enrollment, window size and W3
command defaults dormant; this ledger changes no flags, deployment or interim cap.
