# Confirmed W3 change commitments

Owner: Bitkey firmware team. Last reviewed: 2026-10-06.

[BKW-2549](https://linear.app/squareup/issue/BKW-2549) integrates the
[change commitment engine](../../../lib/wallet/CHANGE_COMMITMENT.md) with the W3
confirmation flow. See that document and the linked design for the derivation,
tree format and hardware measurement procedure.

## What the command does

The app requests a versioned half-open change-index range and supplies the entity
id, nonce and server token binding. The device loads its persisted keyset,
validates the request and presents the RegisterChangeCommitment confirmation.
It accepts no app-supplied root, tweak, chaincode, derivation prefix or arbitrary
signing payload. After the user confirms, the key manager computes the root in
bounded work items, assembles the canonical SAP payload and signs it with the
hardware auth key. The app retrieves the root, range and compact signature using
the original response and confirmation handles.

The request, persisted keyset and hardware auth public key are snapshotted and
bound to the confirmation. A new request cannot replace a live confirmation,
and manager creation cannot replace a commitment confirmation. Existing operations
which explicitly clear the manager can cancel it; they cannot reuse its approval. Polling before
completion returns pending. An invalid handle, failed context check or derivation
failure never returns a root/signature. Invalid-handle polling does not cancel
the legitimate operation. A successful result is consumed once.
The device never persists the commitment.

After the hold, W3 shows **Preparing** and the actual number of change indexes
processed out of the requested total. Counts update at most four times per
second; they are work counts, not a time estimate. After derivation, **Finalizing**
covers root construction and signing. **Continue on phone** appears only once the
signed result is ready. There is no fixed-delay handoff or premature 100% display.
A failure removes the phone prompt and shows a retry message. The cancellation
control remains available, and a completed cancel hold immediately invalidates
the operation rather than waiting through the cancellation presentation.

The key manager publishes a small progress snapshot under the confirmation
manager's mutex. The UI reads it using the exact live confirmation token; no
command scratch memory is shared across threads. CORE retries failed display
sends at a bounded rate, including terminal updates. UXC rejects updates for a
different token, cancelled operation or earlier stage; repeated terminal updates
do not recreate the screen. Other privileged actions retain their existing
confirmed interstitial and timed handoff.

A 128-bit random confirmation token is sent to the UXC with this screen. The UXC
captures it when the hold begins and echoes it on approval. CORE checks it against
both the displayed request and the current manager instance under the manager
mutex. Legacy unbound approval cannot approve this command. This prevents a
stale screen, queued event or pre-reset approval from approving a new request.
The token uses the existing 16-byte UXC send payload budget; the CORE receipt IPC
has a dedicated 16-byte payload.

## Lifetime and interruption

The sysinfo confirmation callback forwards the original encoded result poll to
the key-manager queue without decoding it. Initiation, computation, result polling
and reset therefore access the command state on one privileged thread. A full
queue returns an error without modifying the live session. Private command state
stays in ordinary BSS; the UI event remains in shared memory until consumed.

The key-manager loop processes a bounded engine step after each message or a
50 ms receive timeout while the operation is active. Prefix initialization is a
separate work item. The ordinary indefinite receive behavior remains in place
when idle and on W1.

The complete operation, including any completed result, expires after 60 seconds
from initiation. Cancel, menu navigation, device lock and a new UXC session clear
the confirmation; the key-manager tick then wipes its working state. A power
cycle loses the volatile state. Keyset changes invalidate the operation. UI queue
failure returns an error and clears the request instead of leaving a confirmation
which was never displayed.

W3 uses an existing two-tap flow: removal from the NFC field between initiation
and the result tap is expected. Field removal alone therefore does not cancel the
operation. Continuation must present the original handles before expiry; a fresh
UXC session clears it. Real device interruption, UI and NFC sequencing still need
validation.

## Development configuration and tests

The command is **disabled by default** by the explicit boolean Meson option
`enable_change_commitment_command=false`. While false, it retains the unsupported
response and compiles out command session, engine and UI scratch storage.
Changing a numeric limit or development batch override cannot enable it. W1 is
unchanged. The additive display token fields and small transport buffers remain
present. Use matching CORE and UXC builds for the new command; existing actions
keep their original messages.

App and W3 share the fixed maximum supported window from
[`core/crypto/change_commitment_limits.json`](../../../../core/crypto/change_commitment_limits.json):
**4096 indexes**. Meson generates the C constant directly from this file; there is
no firmware maximum-window tuning option. This bounds supported computation,
not the protocol's non-hardened index domain or the server's independent M
ceiling. Standalone PDVT engine experiments completed counts up to 4096. That
supports using this as the experimental input bound, but does not establish
integrated command acceptance or permission to enable production.

The engineering code default is **16 leaves per work item**. This is an
experimental starting point, not a measured integrated batch recommendation.
At 4096 indexes, the 50 ms idle receive cadence adds 12.8 seconds over 256 leaf
batches, plus separate prefix/signing work items. The old two-leaf test value
would add 102.4 seconds of waits and cannot fit the 60-second lifetime. The new
idle-wait arithmetic excludes crypto, context checks, user approval time, signing
and the second tap; it is not a latency guarantee. Integrated measurements must
establish worst work-item duration and NFC/UI/watchdog/deadline margins before
production enablement. Keep that validation gate separate from the input bound.

After the normal setup creates `build/firmware/w3-core`, enable an explicitly
experimental development image with:

```sh
meson configure build/firmware/w3-core -Denable_change_commitment_command=true
```

Rebuild the development target. For an engineering batch experiment only, add
`-Dchange_commitment_batch_size_dev=<leaves-per-work-item>` to `meson configure`.
Zero uses the code default; a positive override must be at most the shared
supported window. Both normal production and production-signed manufacturing configurations reject
any nonzero development batch override, even though manufacturing uses development
compiler flags. Leave the override at zero for the initial 16-leaf experiment;
record the effective code default or override with the measured results.

After repository setup, run from `firmware/`:

```sh
source activate
inv test --target change-commitment-command-test
inv test --target change-commitment-disabled-test
inv test --target change-commitment-confirmation-test
inv test --target display-controller-test
inv test --target change-commitment-display-test
```

Tests exercise the production command, engine, canonical SAP encoder/signing and
confirmation manager. They check shared roots, independently encoded signed
payloads, input limits, pending/result polling, context replacement, consumed
handles, cancellation, expiry including clock wraparound, queue/resource failures
and the generic-SAP rejection guard. Platform storage, RTOS, UI and auth-key
access use test doubles. The focused display test runs the real LVGL screen and
hold animations, checking progress, delayed work, finalizing, ready, retries,
cancellation overlays, invalidation and existing generic actions. It uses
behavioral assertions without golden-image tolerance. The scan flow's cancel/menu behavior is also exercised.
These host tests do not establish real W3 timing, peak target RAM/stack/flash,
NFC reliability or watchdog margin.

## Before enabling

The PR remains a draft until the pinned W3 firmware build and integrated device
validation are complete. Record board revision, commit, compiler/build options,
flash/RAM/stack, representative latency and worst observed work-item duration.
Exercise cancel, menu/lock, timeout, interrupted taps, UXC reset, power cycle,
keyset switch, invalid handles and repeated initiation while pending. Confirm
that W1 and existing W3 confirmation actions retain their normal behavior. Keep
`enable_change_commitment_command=false` until integrated measurements and
acceptance evidence have been reviewed. The fixed supported window and engineering
batch default do not authorize production enablement.

Use matching CORE and UXC development builds when validating this command. With
a requested window within the shared cap large enough to last beyond 2.5 seconds, check that the
count advances while the cancel control stays usable, that Finalizing does not
show the phone prompt, and that Continue on phone waits for a retrievable signed
result. Cancel during derivation, finalizing and ready; open the cancel overlay
as computation finishes. Repeated/late progress must not cover the overlay or
restore a cancelled prompt. Check failure and keyset invalidation both before
the approval hold and after readiness. These device checks remain outstanding;
host rendering and target compilation do not establish actual timing or memory
margin.
