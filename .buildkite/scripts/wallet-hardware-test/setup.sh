#!/usr/bin/env bash
# Prepares the bench checkout for `pytest ... --skip-build`: unpacks the
# downloaded firmware into the normal build directory and installs the Python
# requirements, so CI and local runs share the same pytest entry point.
set -euo pipefail

buildkite-agent artifact download firmware-build.zip . --step firmware-artifact

# The zip mirrors firmware/build/firmware/, e.g. w3-core/app/w3-core/application/*.signed.elf.
rm -rf firmware/build/firmware
mkdir -p firmware/build/firmware
unzip -q firmware-build.zip -d firmware/build/firmware
rm -f firmware-build.zip

# The release the fwup and mfg_test suites update from (see download-firmware.sh).
if [[ "${WALLET_HIL_TEST_SUITE:-}" == fwup || "${WALLET_HIL_TEST_SUITE:-}" == mfg_test ]]; then
  buildkite-agent artifact download "fwup-release/*" firmware/build/ --step firmware-artifact
fi

mkdir -p artifacts

cd firmware
. bin/activate-hermit
python -m pip install --quiet --requirement requirements.txt

# The bench's NFC reader stops answering once it has been powered for long
# enough, so every run starts it cold through the bench's Acroname hub.
python -m pip install --quiet --requirement ../.buildkite/scripts/wallet-hardware-test/requirements.txt
python ../.buildkite/scripts/wallet-hardware-test/power-cycle-nfc-reader.py
