"""Test suite for HKDF-based key derivation."""

from __future__ import annotations

import logging
import sys

import pytest
from bitkey_proto import wallet_pb2 as wallet_pb
from bitkey.secure_channel import SecureChannel
from bitkey.wallet import Wallet

from ..conftest import PlatformConfig
from ..inv_commands import Inv

logger = logging.getLogger()
logger.setLevel(logging.DEBUG)


class TestClassHKDF:

    @pytest.fixture(scope="class", autouse=True)
    def setup(self, request: pytest.FixtureRequest, platform_config: PlatformConfig) -> None:
        """Pre-test setup. Performed once.

        :param request: PyTest fixture request object for command-line arguments.
        :param platform_config: target device platform configuration.
        :returns: ``None``
        """
        logger.info("Setup fixture")
        inv_task = Inv(request, platform_config)
        inv_task.clean()
        inv_task.build()
        inv_task.flash()

    @pytest.mark.parametrize("curve", ["CURVE_P256", "CURVE_ED25519"])
    def test_derive_public_key_is_unknown(
        self,
        wallet: Wallet,
        secure_channel: SecureChannel,
        curve: str,
    ) -> None:
        """HKDF public key derivation has been removed from the firmware.

        The device must answer the command as one it does not know, rather
        than accept it and leave the host waiting for a reply.

        :param wallet: Wallet instance under test.
        :param secure_channel: authenticated secure channel.
        :param curve: curve to request the key on.
        :returns: ``None``
        """
        rsp = wallet.derive_public_key(curve=curve, label='foobar')
        logger.info(str(rsp))
        assert rsp.status == wallet_pb.status.UNKNOWN_MESSAGE


if __name__ == "__main__":
    sys.exit(pytest.main(sys.argv[1:]))
