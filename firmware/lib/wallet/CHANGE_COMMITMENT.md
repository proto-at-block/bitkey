# Firmware change commitments

Owner: Bitkey firmware team. Last reviewed: 2026-10-06.

The [implementation design](https://docs.google.com/document/d/1fragJH8KlyGk0pS2TF4EKxIg97j9o5enRZB4_1y0gmg/edit)
is the protocol source of truth. This document covers the firmware library and
measurement procedure for [BKW-2545](https://linear.app/squareup/issue/BKW-2545).
The confirmed command, signing, NFC dispatch, and session lifecycle belong to
BKW-2549 and are not implemented by this library.

## Engine contract

Initialize the crypto subsystem, then call `wallet_change_commitment_init` with
validated persisted W3 keyset material, range start/count, and the integration's
supported computation bound. Passing a zero cap fails closed. The confirmed W3
consumer owns its supported bound, rollout gate and work-item budget. Those
settings require integrated device validation before enablement. The library validates
keyset version, network, compressed base keys, range arithmetic and the supplied
cap before derivation. App and hardware keys are account-level xpubs; the server
key is a root xpub. Server derivation always uses account zero, independently of
`keyset.account_index`.

The caller owns one fixed-size `wallet_change_commitment_t` per session. Initialize
it once, call `wallet_change_commitment_step` with a bounded number of leaves,
and yield or poll between calls. Six public-child prefix steps occur during
initialization. Each subsequent index uses three HMAC-SHA512 operations, three
scalar additions, leaf hashing and binary carry folding. No terminal public key,
witness script, or scriptPubKey is constructed. No heap allocation is required.
The subtree stack has 32 slots, sufficient for the full non-hardened domain;
only the occupied binary levels are used.

A root is available only after every requested index completes. A crypto failure
invalidates and clears the entire session; no index is skipped. Cancel, keyset
switch, disconnect, or timeout should call `wallet_change_commitment_clear`.
Prefix failures, zero/out-of-range step scalars, and zero cumulative sums reject
registration. A scalar-defined terminal point at infinity still gets a leaf,
matching the core builder; output construction and server reconstruction reject
such points separately.

The resource cap limits the window count N. It is unrelated to the server-owned
inclusive spend-time index ceiling M. The library deliberately accepts valid
ranges above M. Do not derive or advance M from the selected range.

## Conformance

From `firmware/`, after the normal repository setup:

```sh
source activate
inv test --target wallet-change-commitment-test
meson compile -C build/host wallet-change-commitment-benchmark
build/host/lib/wallet/wallet-change-commitment-benchmark 1000
```

The test build renders the exact core JSON fixture into a C header. It checks
base-key context, all cached prefixes, cumulative triples, selected intermediate
leaves, roots, mainnet/testnet recovery, a maximum-index singleton and a 257-leaf
range. Additional tests cover every CT shape through 129 leaves, preserved order
and duplicates, scalar exceptions, fault injection, cancellation, and exact
operation counts (six prefix EC operations and zero terminal EC operations).
The host benchmark is useful for checking the harness; it is **not W3 evidence**.

## W3 measurement procedure

The optional `change-commitment-benchmark --count N` shell command is linked only
into W3 development images when Meson's `enable_change_commitment_benchmark`
option is enabled. It uses public fixture material, never a customer's stored
keyset, and logs only timing/counter values. It neither signs nor persists roots.
Production and production manufacturing builds omit it and retain normal stack
and heap sizes, even if the option remains enabled. The build wrapper resets
`config_mfgtest_prod` on each pass because manufacturing production targets use
`config_prod=false` for their compiler settings.

1. Use the standard W3 build setup for the exact board revision. After the build
   directory exists, run `meson configure build/firmware/w3-core -Denable_change_commitment_benchmark=true`,
   then rebuild the W3 development target. Verify the option is set in that build
   directory. For W3 CORE dev images this option increases the shell task stack
   from 4,096 to 8,192 bytes (the original stack faulted in secp256k1 public
   derivation) and reduces the FreeRTOS heap from 54,000 to 41,712 bytes to
   accommodate it without changing normal or production images. Record both
   the configured heap/stack sizes and `free -v` / `top` results;
   a successful link does not establish adequate runtime heap headroom.
   Record the board, core/UXC versions, compiler/version, optimization,
   commit, and effective configuration. Follow the normal W3 UXC-before-CORE
   flashing procedure on a development device.
2. Run the command for representative counts such as 1, 31, 256, 1000, 2048 and 4096.
   These are experiments, **not proposed production limits**. Capture multiple
   cold/warm repetitions. Record the clock resolution and timer-call baseline.
3. Capture `setup_us` (validation, context and fixed prefixes), `leaves_us`
   (terminal HMAC/scalar/leaf work), `folding_us`, `finish_us`, `total_us`,
   `max_index_us`, and `state_bytes`. The command sleeps one RTOS tick after each
   index, so total includes scheduling/polling time; phase totals exclude that
   deliberate yield. Do not log key material or tweak values.
4. Measure stack high-water mark in the executing task and flash/RAM from linker
   maps. Record engine code size separately from the optional benchmark/fixture
   overhead. Include crypto backend stack use, not just the engine's local frame.
5. Exercise NFC polling, cancellation, UXC progress and watchdog behavior using
   the BKW-2549 command integration before choosing its leaf budget per poll.
   The shell harness measures engine cost and scheduler yielding; it does not
   establish end-to-end NFC responsiveness or confirmation latency.
6. Validate requested windows and the command's engineering batch budget with
   integrated device measurements before enabling its explicit rollout gate.
   Update the live design with accepted timing/memory evidence and any different
   W1 app-selected N. None of these choices changes M.

## W3 CORE development measurements

Measurements on 2026-10-06 used a PDVT development board, CORE app A, at
`adf33f2319635ffa931ca42b9c66ab516ca65fcf` plus the benchmark-only stack/heap
configuration above. The toolchain was GNU Arm Embedded 10.2.1; Meson reported
`buildtype=debug` with explicit `-O2 -g3` C arguments. The initial, warm, and
post-reset series each completed every count successfully:

| Count | Initial total | Warm total | Post-reset total |
| --- | --- | --- | --- |
| 1 | 135,569 us | 135,611 us | 135,518 us |
| 31 | 199,798 us | 199,497 us | 199,503 us |
| 256 | 693,588 us | 691,452 us | 691,496 us |
| 1000 | 2,289,685 us | 2,313,740 us | 2,311,700 us |
| 4096 | 9,016,486 us | 8,997,485 us | 9,014,486 us |

All 15 timing rows were checked against the raw device logs. Totals include the
harness's per-index yield. State size was 1,364 bytes. The 8,192-byte shell stack
had 2,624 bytes minimum unused space, including shell and crypto calls. The
41,712-byte configured heap retained 41,264 minimum-ever free bytes. The original
4,096-byte shell stack overflowed in prefix derivation even at count 1; reducing
the requested window does not fix that setup failure.

The benchmark-enabled development image's `.text + .rodata + .data` increased
by 16,224 bytes versus the benchmark-disabled image. This includes the harness,
fixtures, engine, and shared linker effects, not an engine-only production cost.
Total `.bss` stayed constant because the larger stack and benchmark state traded
against a 12,288-byte heap reduction and different linker alignment. These are
development-image measurements, not production command RAM or stack margins.
The timer reports integer microseconds; its call overhead was not measured.

## Evidence still required

Use 2,048 as the next experimental window count, not a compiled default. Run
`change-commitment-benchmark --count 2048` for initial, warm, and post-reset
measurements. This count has not been measured yet. The harness takes N as an
explicit argument; its benchmark option only enables the command and its
measurement resources.

The BKW-2549 command uses the shared app/W3 supported bound of 4,096 indexes,
an engineering batch budget, and a separate enable switch that defaults off.
The supported bound reflects the completed standalone engine runs; it is not
integrated production acceptance. Matching CORE/UXC tests must establish
confirmation latency, responsiveness, cancellation, watchdog margin and command
stack/heap usage before enablement. The app-selected N and server-only ceiling M
remain separate policies. No production default N is selected here.
