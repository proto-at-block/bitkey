# BDK rusqlite compatibility

Both `bdk 0.30.2` and `bdk_chain 0.23` require rusqlite 0.31, which pins
`libsqlite3-sys 0.28`. Its bundled SQLite is affected by
[RUSTSEC-2026-0459](https://rustsec.org/advisories/RUSTSEC-2026-0459).

This local Cargo patch satisfies BDK's version requirement and re-exports
rusqlite 0.41.1. That release uses `libsqlite3-sys 0.39.1` and SQLite 3.54.1,
which contains the WAL page-size fix. No SQLite implementation is copied here.
Only the feature used by these BDK dependencies, `bundled`, is forwarded.
Statement caching and checked unsigned integer conversions were unconditional
in rusqlite 0.31; the facade enables `cache` and `fallible_uint` to preserve them.

This is compatibility for the API subset used by the two BDK dependencies,
not a general replacement for every rusqlite 0.31 feature. BDK persistence tests
must pass against the forwarded implementation. Remove this patch when both
BDK dependencies support a patched rusqlite release directly.
