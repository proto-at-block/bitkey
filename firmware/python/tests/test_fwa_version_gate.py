import binascii
import struct
import unittest
from unittest.mock import patch

import msgpack
import semver
from bitkey_fwa.constants import (
    ASSET_APP,
    ENV_NON_MFGTEST,
    MIN_VERSION_WSM_KEY_AND_ASSERT_HANDLER_BINDING,
    PRODUCT_W1A,
    PRODUCT_W3A_UXC,
    SECURITY_PROD,
    SLOT_B,
    SUFFIX_ELF,
)
from bitkey_fwa.firmware_tests.fwtest_check_keys import KeyChecks
from bitkey_fwa.firmware_tests.fwtest_check_symbols import SymbolChecks
from bitkey_fwa.fwut import FirmwareUnderTest

LEGACY_VERSION = semver.Version(1, 0, 112)
MIN_VERSION = semver.Version.parse(MIN_VERSION_WSM_KEY_AND_ASSERT_HANDLER_BINDING)


def metadata_bytes(fields) -> bytes:
    packed = msgpack.packb(fields, use_bin_type=True)
    return struct.pack("IH", binascii.crc32(packed), len(packed)) + packed


class FakeSection:
    def __init__(self, data: bytes):
        self._data = data

    def data(self) -> bytes:
        return self._data


class FakeElf:
    def __init__(self, sections):
        self.sections = sections

    def get_section_by_name(self, name):
        return self.sections.get(name)


class TestGetVersion(unittest.TestCase):
    def setUp(self):
        FirmwareUnderTest.reset()
        FirmwareUnderTest.asset = ASSET_APP
        FirmwareUnderTest.slot = SLOT_B
        FirmwareUnderTest.firmware = b""

    def tearDown(self):
        FirmwareUnderTest.reset()

    def set_section(self, name: str, data: bytes):
        FirmwareUnderTest._elf = FakeElf({name: FakeSection(data)})

    def test_reads_app_slot_metadata(self):
        self.set_section(
            ".app_b_metadata_section",
            metadata_bytes({"ver_major": 1, "ver_minor": 0, "ver_patch": 112}),
        )

        self.assertEqual(FirmwareUnderTest.get_version(), LEGACY_VERSION)

    def test_returns_none_for_missing_section(self):
        self.set_section(
            ".app_a_metadata_section",
            metadata_bytes({"ver_major": 1, "ver_minor": 0, "ver_patch": 112}),
        )

        self.assertIsNone(FirmwareUnderTest.get_version())

    def test_returns_none_for_unreadable_metadata(self):
        for data in (b"", b"\x00" * 6, b"\xff" * 64):
            with self.subTest(data=data):
                self.set_section(".app_b_metadata_section", data)
                self.assertIsNone(FirmwareUnderTest.get_version())

    def test_returns_none_for_invalid_version_fields(self):
        test_cases = (
            {"ver_major": 1, "ver_minor": 0},
            {"ver_major": 1, "ver_minor": 0, "ver_patch": "112"},
            {"ver_major": 1, "ver_minor": False, "ver_patch": 112},
            {"ver_major": 1, "ver_minor": 0, "ver_patch": -1},
        )

        for fields in test_cases:
            with self.subTest(fields=fields):
                self.set_section(".app_b_metadata_section", metadata_bytes(fields))
                self.assertIsNone(FirmwareUnderTest.get_version())


class StubKeyChecks(KeyChecks):
    def __init__(self):
        super().__init__("fwtest_verify_wsm_integrity_pubkey")

    def get_elf_symbol_data(self, symbol_name: str, section_name: str) -> bytes:
        self.fail(f"Number of symbols found for {symbol_name}")


class StubSymbolChecks(SymbolChecks):
    def __init__(self):
        super().__init__("fwtest_elf_verify_memfault_assert_handler_link_time_binding")

    def get_elf_symbol(self, symbol_name: str):
        self.fail(f"Number of symbols found for {symbol_name}")


class TestBuildTimeBindingChecks(unittest.TestCase):
    def setUp(self):
        FirmwareUnderTest.reset()
        FirmwareUnderTest.product = PRODUCT_W1A
        FirmwareUnderTest.asset = ASSET_APP
        FirmwareUnderTest.environment = ENV_NON_MFGTEST
        FirmwareUnderTest.security = SECURITY_PROD
        FirmwareUnderTest.suffix = SUFFIX_ELF

    def tearDown(self):
        FirmwareUnderTest.reset()

    def checks(self):
        return (
            ("WSM_INTEGRITY_PUBKEY", StubKeyChecks().fwtest_verify_wsm_integrity_pubkey),
            (
                "assert_platform_handler",
                StubSymbolChecks().fwtest_elf_verify_memfault_assert_handler_link_time_binding,
            ),
        )

    def test_missing_symbols_warn_for_older_firmware(self):
        with patch.object(FirmwareUnderTest, "get_version", return_value=LEGACY_VERSION):
            for symbol_name, check in self.checks():
                with self.subTest(symbol_name=symbol_name):
                    with self.assertRaisesRegex(
                        Warning,
                        rf"{symbol_name} \(firmware 1\.0\.112 predates 1\.2\.14\)",
                    ):
                        check()

    def test_missing_symbols_fail_for_threshold_firmware(self):
        with patch.object(FirmwareUnderTest, "get_version", return_value=MIN_VERSION):
            for symbol_name, check in self.checks():
                with self.subTest(symbol_name=symbol_name):
                    with self.assertRaisesRegex(AssertionError, symbol_name):
                        check()

    def test_missing_symbols_fail_when_version_is_unknown(self):
        with patch.object(FirmwareUnderTest, "get_version", return_value=None):
            for symbol_name, check in self.checks():
                with self.subTest(symbol_name=symbol_name):
                    with self.assertRaisesRegex(AssertionError, symbol_name):
                        check()

    def test_product_filter_still_applies(self):
        FirmwareUnderTest.product = PRODUCT_W3A_UXC

        with patch.object(FirmwareUnderTest, "get_version", return_value=LEGACY_VERSION):
            with self.assertRaisesRegex(unittest.SkipTest, "Wrong product"):
                StubKeyChecks().fwtest_verify_wsm_integrity_pubkey()
