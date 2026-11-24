# iOS

This directory contains the code for the iOS app component of Bitkey. It is mostly UI or implementations that need to be platform-specific. Most business logic and UI and data models live in our shared Kotlin Multiplatform codebase in `ui`, `domain` and `libs` modules.

## SQLCipher

The app compiles `Wallet/Sources/Encryption/sqlite3.c` directly. Its SQLite symbols can also satisfy references from BDK's static libraries, so checking the BDK archives alone does not verify the engine used by the app.

The vendored engine includes the [upstream WAL-read initialization fix](https://sqlite.org/src/info/f9b4ee369557c36c606666bd7e6d8dc4685d87531993d3ce4e7a718aa814a5ac) for CVE-2026-119375. Keep this backport when updating SQLCipher until its upstream source includes the fix.

Run `bash app/ios/Scripts/CI/TestSqlCipher` from the repository root on macOS to check mismatched WAL page sizes, page contents, and buffer bounds. The iOS unit-test CI job also runs it. It uses the app's codec build flags and needs no simulator.

## Deployment

Read our [deployment instructions](https://docs.google.com/document/d/12iE8jP0n9ggoQV7kaZ-f0cQ5M7ejdYOUsOe34lo45qc/edit)!
