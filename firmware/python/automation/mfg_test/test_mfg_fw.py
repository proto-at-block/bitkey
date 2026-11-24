"""Manufacturing firmware test suite."""

from __future__ import annotations

import logging
import sys
import time

import bitkey.bitlog as bitlog
import pytest
from bitkey_proto import mfgtest_pb2 as mfgtest_pb
from bitkey_proto import wallet_pb2 as wallet_pb
from bitkey.comms import NFCTransaction, WalletComms
from bitkey.wallet import Wallet
from tasks.lib.paths import BUILD_FWUP_BUNDLE_DIR

from ..conftest import PlatformConfig
from ..fwup.test_fwup import BOOT_WAIT, RELEASE_DIR, fwup, get_active_versions
from ..inv_commands import Inv
from .. import util

# Device capacitive touch port identifier.
_CAP_TOUCH_PORT: str = "PORT_B"

# Device capacitive touch PIN number.
_CAP_TOUCH_PIN: int = 1

# Takes 11 seconds for the BIST to execute.
_BIST_FINGERPRINT_SELFTEST_TIME: int = 11

# Time (seconds) for the wallet to reset.
_WALLET_RESET_TIME: int = 10

# Bitlog event for fuel gauge initialization.
_FUEL_GAUGE_INIT_EVENT: int = 4

logger = logging.getLogger()
logger.setLevel(logging.DEBUG)


class TestClassMfgFW:

    @pytest.fixture(scope="class", autouse=True)
    def setup(self, platform_config: PlatformConfig, request: pytest.FixtureRequest) -> None:
        """Pre-test setup. Programs a fresh build of the manufacturing firmware
        onto the device.

        :param platform_config: platform configuration for the device under test.
        :param request: PyTest fixture request object for command-line arguments.
        :returns: ``None``
        """
        manufacturing_images: list[tuple[str, str]] = []
        for chip_config in platform_config.chips.values():
            target: str = util.convert_target_app_name(
                chip_config.target,
                platform_config.type,
                platform_config.revision,
                "mfgtest"
            )
            manufacturing_images.append((chip_config.name, target))

        logger.info("Setup fixture")

        # No clean first: it would delete the release in build/fwup-release.
        inv_task = Inv(request, platform_config)
        inv_task.build()
        inv_task.flash(targets=manufacturing_images)

        request.cls.inv_task = inv_task
        request.cls.manufacturing_images = manufacturing_images

    def _drain_logs(self, wallet: Wallet) -> list[bitlog.BitlogEvent]:
        """Drains bitlogs from a Wallet device.

        :param wallet: Wallet instance to retrieve logs from.
        :returns: list of bitlog events.
        """
        events: bytes = b""
        while True:
            rsp = wallet.events()
            logger.info(rsp)

            event_rsp = rsp.events_get_rsp
            status: int = event_rsp.rsp_status
            assert status == event_rsp.events_get_rsp_status.SUCCESS, "Failed to get events."

            event = event_rsp.fragment
            events += event.data
            if event.remaining_size == 0:
                break

        return bitlog.parse_events(events)

    def test_mfgtest_fingerprint_selftest(self, wallet: Wallet) -> None:
        """Verifies the fingerprint sensor self-test (BIST).

        :param wallet: Wallet instance for the device under test.
        :returns: ``None``
        """
        start_rsp = wallet.mfgtest_fingerprint_selftest_start()
        logger.info(start_rsp)
        assert start_rsp.mfgtest_fingerprint_rsp.rsp_status == wallet_pb.status.SUCCESS
        time.sleep(_BIST_FINGERPRINT_SELFTEST_TIME)

        result_rsp = wallet.mfgtest_fingerprint_selftest_get_result()
        logger.info(result_rsp)
        assert result_rsp.mfgtest_fingerprint_rsp.rsp_status == wallet_pb.status.SUCCESS

    def test_mfgtest_fingerprint_calibrate(self, wallet: Wallet) -> None:
        """Verifies the fingerprint sensor calibration.

        :param wallet: Wallet instance for the device under test.
        :returns: ``None``
        """
        calibrate_rsp = wallet.mfgtest_fingerprint_calibrate()
        logger.info(calibrate_rsp)
        assert calibrate_rsp.mfgtest_fingerprint_rsp.rsp_status == wallet_pb.status.SUCCESS

    def test_mfgtest_security_enable(self, wallet: Wallet) -> None:
        """Verifies enabling fingerprint security mode.

        :param wallet: Wallet instance for the device under test.
        :returns: ``None``
        """
        # **WARNING**: DO NOT CHANGE `real` to `True` or you will brick your device!
        security_rsp = wallet.mfgtest_fingerprint_security_enable(real=False)
        logger.info(security_rsp)
        assert security_rsp.mfgtest_fingerprint_rsp.rsp_status == wallet_pb.status.SUCCESS

    def test_mfgtest_security_mode(self, wallet: Wallet) -> None:
        """Verifies querying fingerprint security mode.

        :param wallet: Wallet instance for the device under test.
        :returns: ``None``
        """
        security_rsp = wallet.mfgtest_fingerprint_security_mode()
        logger.info(security_rsp)
        assert security_rsp.mfgtest_fingerprint_rsp.rsp_status == wallet_pb.status.SUCCESS

    def test_device_id(self, wallet: Wallet) -> None:
        """Verifies querying the device ID.

        :param wallet: Wallet instance for the device under test.
        :returns: ``None``
        """
        assy_serial_len: int = 16
        device_id_rsp = wallet.device_id().device_id_rsp
        logger.info(device_id_rsp)

        # Units may not have a programmed MLB or ASSY serial number, so only
        # validate the length if the response indicates they are present.
        assert not device_id_rsp.mlb_serial_valid or len(device_id_rsp.mlb_serial) == assy_serial_len
        assert not device_id_rsp.assy_serial_valid or len(device_id_rsp.assy_serial) == assy_serial_len

    def test_fuel(self, wallet: Wallet) -> None:
        """Verifies querying the fuel gauge.

        :param wallet: Wallet instance for the device under test.
        :returns: ``None``
        """
        fuel_rsp = wallet.fuel().fuel_rsp
        logger.info(fuel_rsp)

        assert fuel_rsp.valid, "Expected to get a valid result from the fuel gauge."

    def test_mfgtest_gpio(self, wallet: Wallet) -> None:
        """Verifies GPIO read operation on the capacitive touch sensor.

        :param wallet: Wallet instance for the device under test.
        :returns: ``None``
        """
        action_value: int = mfgtest_pb.mfgtest_gpio_cmd.mfgtest_gpio_action.Value(
            'READ')
        port_value: int = mfgtest_pb.mfgtest_gpio_cmd.mfgtest_gpio_port.Value(
            _CAP_TOUCH_PORT)

        rsp = wallet.mfgtest_gpio(action_value, port_value, _CAP_TOUCH_PIN)
        logger.info(rsp)

        # PIN is asserted when touch is not present.
        gpio_rsp = rsp.mfgtest_gpio_rsp
        assert gpio_rsp.output == 1, "Expected PIN to be inactive."

    def test_reset(self, wallet: Wallet) -> None:
        """Verifies device reset via NFC.

        :param wallet: Wallet instance for the device under test.
        :returns: ``None``
        """
        _ = self._drain_logs(wallet)

        try:
            _ = wallet.reset()
        except Exception as _:
            pass
        finally:
            # Wait for the device to reset.
            time.sleep(_WALLET_RESET_TIME)

        # Device will be locked after reset, so unlock in order to drain the
        # logs.
        success: bool = wallet.unlock_device(manufacturing=True)
        assert success, "Failed to unlock device."

        # Drain logs to confirm device reset.
        parsed_events: list[bitlog.BitlogEvent] = self._drain_logs(wallet)
        assert any(parsed_event.event == _FUEL_GAUGE_INIT_EVENT for parsed_event in parsed_events), "Expected fuel_gauge_init log"

    @pytest.mark.timeout(900)  # 15 minute timeout
    def test_mfgtest_fwup_upgrade(self, platform_config: PlatformConfig) -> None:
        """Verifies FWUP from a release's MFG Test image to the firmware under test.

        :param platform_config: platform configuration for the device under test.
        :returns: ``None``
        """
        _, version = next(iter(get_active_versions(platform_config).values()))
        self.inv_task.fwup_bundle(version=version)

        self.inv_task.flash(targets=self.manufacturing_images,
                            images={platform: str(RELEASE_DIR.joinpath(f"{target}.signed.elf"))
                                    for platform, target in self.manufacturing_images})
        time.sleep(BOOT_WAIT)
        on_release = get_active_versions(platform_config)

        result = fwup(self.inv_task, BUILD_FWUP_BUNDLE_DIR)
        assert result.succeeded, result.output

        for mcu, (slot, active_version) in get_active_versions(platform_config).items():
            assert active_version == version, f"Expected {mcu} to run {version}, not {active_version}"
            assert slot != on_release[mcu][0], f"Expected {mcu} to switch slots"


if __name__ == "__main__":
    sys.exit(pytest.main(sys.argv[1:]))
