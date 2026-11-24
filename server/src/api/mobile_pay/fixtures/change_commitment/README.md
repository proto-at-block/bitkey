# Private Mobile Pay change commitment enforcement

These HTTP 400 fixtures match the app's BKW-2568 Mobile Pay error contract. `detail`
is a JSON-encoded **string** in the existing error envelope; required enrollment
has no detail. The terminal index-limit detail reports the global server ceiling.

The setup route and active-private-keyset signing path resolve
`f8e-mobile-pay-change-commitment-enforcement` using the server-owned account ID,
with no installation/version attributes supplied by the client. Target rollout by
account key; version/header targeting could let a compromised app evade the gate.
Legacy keysets, recovery sweeps, GET, and DELETE retain their existing behavior.

The deployment configuration `change_commitment_enforcement` defaults to `staged`:
an unavailable, missing, or malformed flag disables this gate. After client
compatibility/enrollment rollout, set it to `cutover`: unknown flag state then
requires enforcement. Explicit `false` remains the operator kill switch in either
mode. No checked-in production setting enables the feature.

The server uses one global inclusive spending ceiling, `MAX_CHANGE_INDEX = 10_000`.
Registration and keyset responses do not expose M, and root replacement never
changes it. No separate policy configuration is needed. Registration accepts any
nonempty range in the non-hardened protocol domain, including coverage above M.
Verification accepts at most 31 proof siblings and never computes the registered
tree, so it does not need the app or firmware computation-window limit.

The proof rule runs before daily-spend record fetching (which may create empty
records), WSM co-signing, and signed-response cache lookup. It uses the same shared
subtype-0/SPK/witness-script classifier as outflow accounting. Valid proofs alone
never classify an output as change. All ordinary daily-limit rules and the
interim private change cap remain in place.

## Rollout prerequisites

Finish deployment to **every account writer** before enabling registration. Older
writers deserialize away unknown commitment fields and can erase a registered
root on an unrelated whole-account write. After enrollment, rollback must retain
or backport field-preserving writers. Disabling enforcement alone does not make
an older writer safe.

The [integration acceptance ledger](ACCEPTANCE.md) records host coverage and the
remaining physical-device/live-WSM evidence for BKW-2555/BKW-2556. Staged validation,
compatible app/firmware enrollment, and the final cutover remain rollout work.
Keep the interim cap until cutover is verified; BKW-2557 owns its removal. This PR
changes no live flags, IAM, or deployment.
