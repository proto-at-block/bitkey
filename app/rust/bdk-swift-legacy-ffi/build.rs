fn main() {
    // Reuse the legacy Android interface while retaining the Swift library's existing ABI prefix.
    uniffi::generate_scaffolding_for_crate("../bdk-android-ffi/src/bdk.udl", "bdkffi_legacy")
        .unwrap();
}
