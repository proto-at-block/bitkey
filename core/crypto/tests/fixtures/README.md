# Change commitment fixtures

`change_commitment.json` pins BKCC1 leaf version 1 and CCDT subtype-1 proof codec
version 1. All byte strings are lowercase hex. Role arrays are ordered app,
hardware, server. Ranges are half-open; proof positions are relative to the range.

Regenerate from the repository root:

```sh
. bin/activate-hermit
python3 core/crypto/tests/fixtures/generate_change_commitment.py
```

The generator uses only Python's standard library. It independently implements
BIP32 private derivation, scalar accumulation, sortedmulti scripts, and recursive
Certificate Transparency tree splitting. Rust tests compare these vectors with
the production scalar-only builder, proof codec/verifier, and existing descriptor
derivation. The fixture keys are deterministic test material, never wallet keys.

The normal cases include both coin types, recovered hardware account 7 with server
account 0, nonzero range starts, every position in small unbalanced trees, the
maximum non-hardened index, and a 257-leaf tree with position 256. Larger cases
contain every leaf hash and selected complete output/proof records. Scalar cases
inject the left HMAC half to exercise negligible-probability failures and terminal
infinity: that scalar remains valid for a commitment, but fails public-key output
construction. Repeated leaves pin multiplicity and the absence of duplicate-last
padding.

The verifier requires the root, range, and leaf version from authenticated
registration metadata. These fixtures do not replace registration authorization
or output/witness-script ownership checks.
