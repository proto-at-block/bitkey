"""Tests for exercising firmware update (FWUP) over NFC against a real device.

A device only accepts an update to a newer version than it runs, and the
firmware under test is at least as new as every release, so the tests that
update start the device on an older release. Its signed application ELFs are
expected in ``build/fwup-release``, so this suite and mfg_test do not clean the
build directory first. The other suites' setup does, unless run with
--skip-build.
"""

import json
import logging
import shutil
import sys
import time
from pathlib import Path

import allure
import pytest

import wallet_pb2
from bitkey.comms import NFCTransaction, WalletComms
from bitkey.fwup import get_fwup_order_for_product
from bitkey.wallet import Wallet
from tasks.lib.paths import BUILD_FWUP_BUNDLE_DIR, BUILD_ROOT_DIR

from ..conftest import PlatformConfig
from ..inv_commands import FwupResult, Inv

logger = logging.getLogger()
logger.setLevel(logging.DEBUG)

# Signed application ELFs of the release the tests update from.
RELEASE_DIR = BUILD_ROOT_DIR.joinpath("fwup-release")

# Seconds for the device to come back on NFC after a flash or an update.
BOOT_WAIT = 15

# Byte to corrupt in an application image: past its header and version, inside
# the code its signature covers.
CORRUPT_IMAGE_OFFSET = 0x1000

# Active slot and the version it runs, by MCU name.
ActiveVersions = dict[str, tuple[int, str]]


class TestClassFwup:
    """Test suite for firmware update."""

    @pytest.fixture(scope="class", autouse=True)
    def setup(self, request: pytest.FixtureRequest, platform_config: PlatformConfig) -> None:
        """Pre-test setup. Performed once.

        Flashes the firmware under test and bundles it at the version it reports.

        :param request: PyTest fixture request object for command-line arguments.
        :param platform_config: target device platform configuration.
        :returns: ``None``
        """
        logger.info("FWUP tests")

        inv_task = Inv(request, platform_config)
        inv_task.build()
        inv_task.flash()
        time.sleep(BOOT_WAIT)

        _, version = next(iter(get_active_versions(platform_config).values()))
        inv_task.fwup_bundle(version=version)

        request.cls.inv_task = inv_task
        request.cls.version = version

    @pytest.fixture
    def on_release(self, platform_config: PlatformConfig) -> ActiveVersions:
        """Flashes the release the tests update from.

        :param platform_config: target device platform configuration.
        :returns: what each MCU runs.
        """
        self.inv_task.flash(images={platform: str(RELEASE_DIR.joinpath(f"{chip.target}.signed.elf"))
                                    for platform, chip in platform_config.chips.items()})
        time.sleep(BOOT_WAIT)
        return get_active_versions(platform_config)

    @pytest.fixture
    def on_head(self, platform_config: PlatformConfig) -> ActiveVersions:
        """Flashes the firmware under test.

        :param platform_config: target device platform configuration.
        :returns: what each MCU runs.
        """
        self.inv_task.flash()
        time.sleep(BOOT_WAIT)
        return get_active_versions(platform_config)

    def test_corrupted_firmware(self, on_release: ActiveVersions, platform_config: PlatformConfig) -> None:
        """This test verifies that FWUP is rejected for corrupted firmware.

        :param on_release: what each MCU runs before the update.
        :param platform_config: target device platform configuration.
        :returns: ``None``
        """
        bundle = copy_bundle("fwup-bundle-corrupted-firmware")
        for image in bundle.glob("*-app-b-*.signed.bin"):
            corrupt_file(image, CORRUPT_IMAGE_OFFSET)

        result = fwup(self.inv_task, bundle)
        assert not result.succeeded, "FWUP succeeded when it shouldn't have"
        assert "rsp_status: SIGNATURE_INVALID" in result.output, "Expected SIGNATURE_INVALID to be in response output"
        assert get_active_versions(platform_config) == on_release, "Firmware changed when it shouldn't have"

    def test_corrupted_signature(self, on_release: ActiveVersions, platform_config: PlatformConfig) -> None:
        """This test verifies that FWUP is rejected for corrupted signatures.

        :param on_release: what each MCU runs before the update.
        :param platform_config: target device platform configuration.
        :returns: ``None``
        """
        bundle = copy_bundle("fwup-bundle-corrupted-signature")
        for signature in bundle.glob("*-app-b-*.detached_signature"):
            corrupt_file(signature)

        result = fwup(self.inv_task, bundle)
        assert not result.succeeded, "FWUP succeeded when it shouldn't have"
        assert "rsp_status: SIGNATURE_INVALID" in result.output, "Expected SIGNATURE_INVALID to be in response output"
        assert get_active_versions(platform_config) == on_release, "Firmware changed when it shouldn't have"

    def test_fwup_invalid_version(self, on_head: ActiveVersions, platform_config: PlatformConfig) -> None:
        """This test verifies that FWUP is rejected for versions <= current version.

        :param on_head: what each MCU runs before the update.
        :param platform_config: target device platform configuration.
        :returns: ``None``
        """
        result = fwup(self.inv_task, BUILD_FWUP_BUNDLE_DIR)
        assert result.succeeded, result.output
        assert "Update not needed" in result.output, "Expected the same version to be skipped"

        bundle = copy_bundle("fwup-bundle-invalid-version")
        set_bundle_version(bundle, "0.0.1")
        result = fwup(self.inv_task, bundle)
        assert not result.succeeded, "FWUP succeeded when it shouldn't have"
        assert "Update rejected" in result.output, "Expected the older version to be rejected"
        assert get_active_versions(platform_config) == on_head, "Firmware changed when it shouldn't have"

    @pytest.mark.timeout(900)  # 15 minute timeout
    def test_fwup_upgrade(self, on_release: ActiveVersions, platform_config: PlatformConfig) -> None:
        """This test verifies that FWUP updates every MCU from the release to the firmware under test.

        :param on_release: what each MCU runs before the update.
        :param platform_config: target device platform configuration.
        :returns: ``None``
        """
        result = fwup(self.inv_task, BUILD_FWUP_BUNDLE_DIR)
        assert result.succeeded, result.output

        for mcu, (slot, version) in get_active_versions(platform_config).items():
            assert version == self.version, f"Expected {mcu} to run {self.version}, not {version}"
            assert slot != on_release[mcu][0], f"Expected {mcu} to switch slots"


@allure.step("Get active slot and version of each MCU")
def get_active_versions(platform_config: PlatformConfig) -> ActiveVersions:
    """Reads the active slot, and the version in it, of each MCU over NFC.

    :param platform_config: target device platform configuration.
    :returns: active slot and version by MCU name.
    """
    active_versions: ActiveVersions = {}
    comms = WalletComms(NFCTransaction())
    with Wallet(comms=comms, product=platform_config.product) as wallet:
        for role in get_fwup_order_for_product(platform_config.product):
            mcu = Wallet.role_to_chip_name(platform_config.product, role)
            metadata = wallet.metadata(mcu=mcu).meta_rsp
            slot = (metadata.meta_slot_a if metadata.active_slot == wallet_pb2.firmware_slot.SLOT_A
                    else metadata.meta_slot_b)
            active_versions[mcu] = (metadata.active_slot,
                                    f"{slot.version.major}.{slot.version.minor}.{slot.version.patch}")
    comms.close()
    logger.info(active_versions)
    return active_versions


@allure.step("FWUP from {bundle}")
def fwup(inv_task: Inv, bundle: Path) -> FwupResult:
    """Updates the device from a bundle and waits for it to come back.

    :param inv_task: invoke wrapper for the device under test.
    :param bundle: FWUP bundle directory.
    :returns: result of the update.
    """
    result = inv_task.fwup_fwup(bundle_dir=str(bundle))
    logger.info(result.output)
    time.sleep(BOOT_WAIT)
    return result


@allure.step("Copy FWUP bundle to {name}")
def copy_bundle(name: str) -> Path:
    """Copies the bundle of the firmware under test for a test to alter.

    :param name: name of the copy in the build directory.
    :returns: path to the copy.
    """
    bundle = BUILD_ROOT_DIR.joinpath(name)
    shutil.rmtree(bundle, ignore_errors=True)
    shutil.copytree(BUILD_FWUP_BUNDLE_DIR, bundle)
    return bundle


@allure.step("Set bundle version to: {version}")
def set_bundle_version(bundle: Path, version: str) -> None:
    """Rewrites the version a bundle offers the device.

    :param bundle: FWUP bundle directory.
    :param version: semantic version string.
    :returns: ``None``
    """
    manifest_file = bundle.joinpath("fwup-manifest.json")
    manifest = json.loads(manifest_file.read_text())
    manifest["fwup_bundle"]["version"] = version
    manifest_file.write_text(json.dumps(manifest))


@allure.step("Corrupt file ({file})")
def corrupt_file(file: Path, offset: int = 0) -> None:
    """Flips one bit of a file.

    :param file: file to corrupt.
    :param offset: offset of the byte to corrupt.
    :returns: ``None``
    """
    with open(file, 'r+b') as f:
        b = bytearray(f.read())
        b[offset] ^= 1
        f.seek(0)
        f.write(b)


if __name__ == "__main__":
    sys.exit(pytest.main(sys.argv[1:]))
