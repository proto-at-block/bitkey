"""Offline regression tests for grant signatures, using vectors from python-ecdsa."""

import ctypes

import pytest
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

from bitkey.grant_protocol import GrantRequest, MockApp, MockServer, _sign_deterministic, _verify


@pytest.fixture
def app():
    app = MockApp()
    app.app_auth_private_key = ec.derive_private_key(42, ec.SECP256K1())
    app.app_auth_public_key = app.app_auth_private_key.public_key()
    return app


@pytest.mark.parametrize("data, expected", [
    (b"sample", "ea132b615fb56e7b248228c171d5af274820f661bc3ba16c8976d3e6a1ebeedb3"
                "36a58e4b83048e60d6c9eafaa11e690bb1e6ecc273a8cac700fb582fa23e17f"),
    # The legacy signer produces high-s for this message before normalization.
    (b"test", "08df9203058f85f6ad847dcd54fe68b9bee52b74605d1fcd74f449f3494896c67"
              "7273024fff61b293f28e5226b64cdb53496820d243705b0c2791e572496a23a"),
])
def test_signatures_match_legacy_low_s_vectors(app, data, expected):
    assert _sign_deterministic(app.app_auth_private_key, data) == bytes.fromhex(expected)


@pytest.mark.parametrize("key_format", [PublicFormat.CompressedPoint, PublicFormat.UncompressedPoint, None])
def test_verify_accepts_supported_public_key_encodings(app, key_format):
    pubkey = app.app_auth_public_key.public_bytes(Encoding.X962, key_format or PublicFormat.UncompressedPoint)
    if key_format is None:
        pubkey = pubkey[1:]  # Raw x||y, without the SEC1 prefix.
    signature = _sign_deterministic(app.app_auth_private_key, b"test")
    _verify(pubkey, signature, b"test")
    _verify(pubkey, (ctypes.c_uint8 * 64).from_buffer_copy(signature), b"test")


@pytest.mark.parametrize("mutation", ["empty", "short", "padded_s", "long", "tampered"])
def test_verify_rejects_invalid_signatures(app, mutation):
    signature = _sign_deterministic(app.app_auth_private_key, b"test")
    signatures = {
        "empty": b"",
        "short": signature[:-1],
        "padded_s": signature[:32] + b"\x00" + signature[32:],
        "long": signature + b"\x00",
        "tampered": bytes([signature[0] ^ 1]) + signature[1:],
    }
    with pytest.raises(InvalidSignature):
        _verify(app.get_compressed_public_key(), signatures[mutation], b"test")


def test_verify_rejects_tampered_data(app):
    signature = _sign_deterministic(app.app_auth_private_key, b"test")
    with pytest.raises(InvalidSignature):
        _verify(app.get_compressed_public_key(), signature, b"test!")


def test_grant_signatures_match_legacy_vectors(app):
    request = GrantRequest(
        device_id=bytes(range(8)),
        challenge=bytes(range(16)),
        signature=bytes.fromhex(
            "b537c1e548e54240b192603f293a7ec4c4de54d5ee6b6bd3a804cd89b0d567679"
            "5db73dbf8ddc49d59f56fdbdacf6091bb67311c1b9a06dc4249256c98632891"
        ),
    )
    app_signature = app.sign_grant_request(request)
    assert app_signature == bytes.fromhex(
        "a878f99a6260b313c63236fb9068a3e2c959be7c0404066cd9ab31f91ddeab535"
        "c7a1fbf4d7ef42336c67dcfa566e70659cce1ca972a4c43a5991c94b899cc44"
    )
    grant = MockServer().sign_grant_for_request(
        request,
        app_signature,
        hw_auth_pubkey=bytes.fromhex("03fe72c435413d33d48ac09c9161ba8b09683215439d62b7940502bda8b202e6ce"),
        verify_app_signature=True,
        app_pubkey=app.get_compressed_public_key(),
    )
    assert bytes(grant.wsm_signature) == bytes.fromhex(
        "57f1ee700214264c55119509a0e674feba33b9be83e26000afdc373d9894f7254"
        "f376d87a48e84208ede5ce6c872b49b0f6ae0d19bdf3dc664416680d7d964ae"
    )
