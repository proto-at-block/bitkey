# Legacy Swift BDK library

This crate rebuilds the `bdkFFILegacy.xcframework` consumed by the legacy iOS
wallet bindings in `app/third_party/spm/bdk-swift-legacy`. It shares the Rust
implementation and UDL with `bdk-android-ffi`, with the existing
`bdkffi_legacy` library and UniFFI symbol prefix.

Build from the app Rust workspace and its patched lockfile. From this directory,
run `just vendor-framework` on macOS with Xcode installed. It rebuilds device
arm64 and simulator arm64/x86_64 archives and replaces the committed libraries.
The Swift bindings and headers remain unchanged; verify their UniFFI checksums
against the rebuilt library before publishing an update.
