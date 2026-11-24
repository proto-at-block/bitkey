# Change commitment registration wire fixtures

Owner: Bitkey Wallet. Last reviewed: 2026-10-06.

These fixtures define the JSON boundary shared with the mobile F8e client, whose
jvmTest suite loads them directly from this directory. The
protocol is specified in the [implementation design](https://docs.google.com/document/d/1fragJH8KlyGk0pS2TF4EKxIg97j9o5enRZB4_1y0gmg/edit).

`POST /api/accounts/{account_id}/keysets/{keyset_id}/change-commitment` accepts the
four fields in `registration_request.json`. It rejects unknown fields, including
client attempts to set `max_change_index`. The success response contains only
`change_commitment`, including the server's RFC3339 `registered_at`.

The GET keysets fixtures preserve existing response fields. Private keysets have
a null commitment before registration. Neither response exposes spend policy.

`replacement_response.json` deliberately covers indices beyond the global,
inclusive server spending ceiling M = 10,000. Replacement changes only the
active commitment and cannot advance that ceiling. Registration accepts any
nonempty range within the non-hardened index domain; it does not enforce M or an
app/firmware computation window. Spend verification processes at most 31 proof
siblings and does not build the registered tree. Registration requires normal
authorization and does not require a separate deployment policy configuration.

W3 requires both factors over the `RegisterChangeCommitment` Action Proof:
`eid` is the path keyset ID, `lv` is the decimal leaf version, `range` is
`start..end`, and `root` is lowercase hex. The framework adds the header nonce
and the JWT token binding. The account path must match the authenticated account.
W1 uses existing `X-App-Signature` and `X-Hw-Signature` dual PoP; this retains the
accepted app-authored-root and blind-tap limitation.

The account replacement and W3 replay receipt commit in one conditional DynamoDB
transaction. A concurrent account update returns 409 for refetch/retry. Replaying
a committed W3 request returns its original response and never restores an old
root. That cached response may be stale after another registration: GET keysets
is authoritative for the currently active commitment. There is one active root,
with no retained-root grace period. W1 retains the existing no-replay-cache flow.

Spend-time proof enforcement and its three error codes belong to BKW-2551.
