# Vendored bdk-swift 0.32.1

This directory vendors https://github.com/bitcoindevkit/bdk-swift at version 0.32.1 so that 
both can exists side by side allowing for incremental migration. **Do not delete!**

The committed native archives are rebuilt from `app/rust/bdk-swift-legacy-ffi`,
which shares the legacy Android implementation and the app Rust lockfile.
Run `just vendor-framework` from that crate on macOS, then
`python3 app/rust/verify-bdk-sqlite.py` from the repository root to check the
SQLite implementation in all shipped BDK libraries. Preserve the existing
Swift API and verify its UniFFI checksums when updating the archives.
