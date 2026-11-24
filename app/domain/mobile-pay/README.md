# Mobile Pay

Domain services for Mobile Pay spending limits and change commitment signing.

Owner: Bitkey mobile team. Last reviewed: 2026-10-29.

## Change commitment controls

`mobile-change-commitment-signing` defaults off and controls proof attachment and
reactive recovery after a server proof rejection. With it off, Mobile Pay uses the
existing tweak/sign path, even when a wallet retains commitment metadata. Turning
it off does not delete metadata or cancel an already-submitted request; its result
must still be retained.

`mobile-change-commitment-enrollment` independently controls new hardware-authorized
registrations. Pausing enrollment does not stop enrolled wallets from proving
already-covered outputs while commitment signing remains enabled.

Create and configure the signing flag remotely before rollout. Enable compatible
app proof signing and validate affected accounts before enabling server enforcement.
For rollback, follow [BKW-2556](https://linear.app/squareup/issue/BKW-2556):

1. Pause enrollment.
2. Before disabling server commitment enforcement, restore and verify the interim
   private change cap, or disable affected Mobile Pay signing. If the interim cap
   implementation was removed, restore compatible server code first; obsolete flags
   alone do not restore the cap. Alternatively retain commitment enforcement and
   compatible app proof signing.
3. Only after the protected server rollback is in place, disable server commitment
   enforcement for affected accounts, then disable app commitment signing.
4. Retain commitment metadata and metadata-preserving server account writers.
   Restore and validate compatible app proof signing before resuming enforcement.

## Signing and server policy

The app proves the actual finalized PSBT indices. Verified local metadata that covers
those indices avoids an initial keyset refresh and write. Missing coverage is
refreshed before asking for hardware authorization; a typed proof rejection permits
one authoritative resync. Each operation permits at most two logical signing attempts
and one hardware-authorized registration. Each attempt uses the ordinary signing
HTTP client, including transport retries and authentication refresh/resend; this is
not a cap on physical POSTs. Only typed commitment/proof rejection starts another
proof attempt. Current-account checks protect registration and metadata persistence,
and metadata writes use compare-and-set. Successful responses are returned normally,
and the caller retains normal coroutine cancellation.

The maximum change index M is server-owned policy. Registration and keyset reads do
not expose it, and a commitment range or configured window size N is not a substitute.
An uncovered output above M can require one hardware-authorized registration before
the signing endpoint rejects it. `CHANGE_INDEX_LIMIT_EXCEEDED` is terminal: no further
automatic registration or signing retry follows, and the UI offers existing hardware
transaction signing. Registration never raises M.
