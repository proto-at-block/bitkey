# Verifiable builds for Android

This directory contains scripts needed for building reproducible builds and their consecutive verification.

The `release` directory contains scripts primarily used in CI for producing release builds.

The `verification` directory contains `verify-android-apk` which automates the full verification process - from downloading the APK from the phone, building the local version, to comparing the results.
The directory also contains `steps` directory which holds scripts for each of the verification steps.

## Ubuntu build dependencies

The `Dockerfile` uses a fixed Ubuntu base image and a dated Ubuntu APT archive snapshot
(`UBUNTU_APT_SNAPSHOT`). Both are part of the build inputs for a release tag. Ubuntu
removes superseded package versions from its live repositories, so do not change the
Dockerfile to use live repositories or unpinned packages to resolve an install failure:
that would make an older tagged release difficult to verify later.

A [monthly workflow](../../../.github/workflows/refresh-android-ubuntu-apt-snapshot.yml)
opens a review PR to advance the snapshot date. Each snapshot date uses its own branch;
reruns leave an existing review branch untouched so package-pin edits are preserved.
If a run pushes the branch but fails before opening the PR, the next run creates
one from that branch without resetting it. A closed PR for the date requires manual
inspection rather than an automatic replacement.
Review available security updates and update package pins *in the same PR* as
needed; the snapshot update alone does not
install newer security fixes. Require the full **Tests verifiability of Android release
builds** PR check to pass before merging. Existing release tags retain their original
snapshot; never rewrite tags to refresh their dependencies. The snapshot endpoint is
Ubuntu's [snapshot service](https://documentation.ubuntu.com/server/how-to/software/snapshot-service/).

> [!NOTE]
> To run the verification build,
> you need either an x86_64 machine.
> So either one of:
>
> - Intel macOS
> - x86_64 Linux distribution
> - x86_64 Windows installation with WSL2
>
> Once Google adds linux/arm64 support for Android SDK,
> we'll update our scripts to support running on Apple Silicon macOS.
> This limitation stems from the `aapt2` binary crashing
> when emulated using Apple's Rosetta 2.

## Verifying on your machine

### Requirements

You'll need:

- an x86_64 machine:
  - Intel macOS,
  - x86_64 Linux distribution,
  - or x86_64 Windows installation with WSL2
- Android SDK with ANDROID_HOME set
- Docker
- an Android phone with Bitkey installed
- experience with terminal

### Prep work

1. Clone the bitkey repository and check out the release you're verifying

    ```sh
    git clone https://github.com/proto-at-block/bitkey.git
    cd bitkey
    git checkout app/<version>
    git submodule update --init --recursive
    ```

    Replace `<version>` with the version of the Bitkey app installed on your phone,
    e.g. `git checkout app/2026.30.0`.
    All release tags are listed on the [releases page](https://github.com/proto-at-block/bitkey/releases).

> [!IMPORTANT]
> Always build from the `app/<version>` tag matching the APK you're verifying.
> The `main` branch may contain source published after that release
> (for example server or firmware updates)
> and is not expected to reproduce the released APK.

2. Activate Hermit

    ```sh
    source bin/activate-hermit
    ```

3. Download bundletool

    ```sh
    curl -L -o bundletool.jar https://github.com/google/bundletool/releases/download/1.15.6/bundletool-all-1.15.6.jar
    export BUNDLETOOL="$(pwd)/bundletool.jar"
    ```

4. Export AAPT2

    ```sh
    export AAPT2="$ANDROID_HOME/build-tools/36.0.0/aapt2"
    ```

5. Connect your phone using USB and make sure it's authorized for USB debugging

### Running verification

The verification script `app/verifiable-build/android/verification/verify-android-apk` takes two parameters:
- Bitkey repository path
- Work directory to perform verification in

Assuming you followed the commands in [Prep work](#prep-work),
you should be inside the `bitkey` directory containing the sources.
To begin verification, run the script like so:

```sh
app/verifiable-build/android/verification/verify-android-apk . verify-apk
```

Published release source includes
`app/verifiable-build/android/release-build-date.txt`.
The verification build uses this date automatically when it exists.

Once the script finishes,
look through its output.
It should end with builds being identical.

> [!IMPORTANT]
> Depending on your phone's locale,
> the verification may fail
> due to a mismatch between `bundletool` and **Google Play** behaviors.
>
> If the verification fails, navigate to `verify-apk/from-device-downloaded`.
> In there you should see multiple `.apk` files.
> Notice files named like `split_config.en.apk`, `split_config.fr.apk` etc.
> These files contain localized resources for the language `en`, `fr` etc.
>
> Then navigate to `verify-apk/locally-built/apks` and note any missing languages.
> Once you find missing languages, go to your phone's settings.
> Add all the languages that were missing as secondary languages.
> 
> Once added, rerun verification.
> If the verification still fails,
> please reach out to us.

## Verification notes

### `bundletool` vs **Google Play** mismatch

Although Google Play should be using `bundletool`,
APKs extracted from an AAB differ in more than just a signature.

As mentioned above,
we noticed a mismatch between language APKs downloaded by **Google Play**
and those produced by `bundletool`.
We use the `--connected-device` flag when invoking `bundletool build-apks`,
which should produce the same set of APKs.
However,
looking at the output of `bundletool get-device-spec`,
the `supportedLocales` list is often missing some languages that **Google Play** downloaded to the device.

Another such difference are names of extracted APKs.
We use the `normalize-apk-names-new` script to rename APK files to matching names.

### `resources.arsc` mismatch

Until recently,
once we normalized the APK names and contents,
we could just run `diff -r` to check for identity.
Unfortunately **Google Play** has changed how they build `resources.arsc`.
From our testing,
it seems like they are using a [previously reserved byte](https://android.googlesource.com/platform/frameworks/base/+/master/libs/androidfw/include/androidfw/ResourceTypes.h#1405).
When built using `bundletool`, that byte is always `0`,
thus making direct comparison using `diff` impossible.

Since resources are important part of the application,
we're using `aapt2 diff` to check for differences between APKs from device and from `bundletool`.
