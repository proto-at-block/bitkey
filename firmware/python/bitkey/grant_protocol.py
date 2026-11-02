import ctypes
from enum import IntEnum
from typing import Union
from dataclasses import dataclass

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature, encode_dss_signature
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

GRANT_PROTOCOL_VERSION = 1
GRANT_DEVICE_ID_LEN = 8
GRANT_CHALLENGE_LEN = 16
GRANT_SIGNATURE_LEN = 64
SHA256_DIGEST_SIZE = 32


def _sign_deterministic(private_key: ec.EllipticCurvePrivateKey, data: bytes) -> bytes:
    """Signs data with RFC6979 ECDSA-SHA256 and returns a low-s raw r||s signature."""
    r, s = decode_dss_signature(private_key.sign(data, ec.ECDSA(hashes.SHA256(), deterministic_signing=True)))
    s = min(s, private_key.curve.group_order - s)
    return r.to_bytes(32, 'big') + s.to_bytes(32, 'big')


def _verify(pubkey: bytes, signature: bytes, data: bytes) -> None:
    """Verifies a raw r||s ECDSA-SHA256 signature.

    pubkey may be SEC1 compressed (33 bytes), uncompressed (65 bytes), or raw x||y (64 bytes).
    Raises ValueError for an invalid public key and InvalidSignature for an invalid signature.
    """
    signature = bytes(signature)
    if len(signature) != GRANT_SIGNATURE_LEN:
        raise InvalidSignature(f"signature must be {GRANT_SIGNATURE_LEN} bytes")
    if len(pubkey) == 64:
        pubkey = b'\x04' + pubkey
    public_key = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256K1(), bytes(pubkey))
    der_signature = encode_dss_signature(int.from_bytes(signature[:32], 'big'), int.from_bytes(signature[32:], 'big'))
    public_key.verify(der_signature, data, ec.ECDSA(hashes.SHA256()))


class GrantAction(IntEnum):
    ACTION_INVALID = 0
    ACTION_FINGERPRINT_RESET = 1


class GrantRequest(ctypes.Structure):
    _pack_ = 1 # Ensure packed alignment
    _fields_ = [
        ("version", ctypes.c_uint8),
        ("device_id", ctypes.c_uint8 * GRANT_DEVICE_ID_LEN),
        ("challenge", ctypes.c_uint8 * GRANT_CHALLENGE_LEN),
        ("action", ctypes.c_uint8), # Uses smallest type due to packing
        ("signature", ctypes.c_uint8 * GRANT_SIGNATURE_LEN), # HW Auth Signature
    ]

    def __init__(self, version: int = GRANT_PROTOCOL_VERSION,
                 device_id: bytes = b'\x00'*GRANT_DEVICE_ID_LEN,
                 challenge: bytes = b'\x00'*GRANT_CHALLENGE_LEN,
                 action: Union[GrantAction, int] = GrantAction.ACTION_FINGERPRINT_RESET,
                 signature: bytes = b'\x00'*GRANT_SIGNATURE_LEN):
        super().__init__()
        self.version = version

        if not isinstance(device_id, bytes) or len(device_id) != GRANT_DEVICE_ID_LEN:
            raise ValueError(f"device_id must be bytes of length {GRANT_DEVICE_ID_LEN}")
        self.device_id[:] = device_id

        if not isinstance(challenge, bytes) or len(challenge) != GRANT_CHALLENGE_LEN:
            raise ValueError(f"challenge must be bytes of length {GRANT_CHALLENGE_LEN}")
        self.challenge[:] = challenge

        # Allow passing either the enum or its value
        if isinstance(action, GrantAction):
            self.action = action.value
        elif isinstance(action, int):
             # Basic check if value is defined in enum
             if action not in GrantAction.__members__.values():
                 raise ValueError(f"Invalid integer value for GrantAction: {action}")
             self.action = action
        else:
            raise TypeError("action must be GrantAction enum or integer")

        if not isinstance(signature, bytes) or len(signature) != GRANT_SIGNATURE_LEN:
            raise ValueError(f"signature must be bytes of length {GRANT_SIGNATURE_LEN}")
        self.signature[:] = signature


    def serialize(self) -> bytes:
        """Converts the ctypes Structure instance to bytes."""
        return bytes(self)

    @classmethod
    def deserialize(cls, data: bytes) -> 'GrantRequest':
        """Creates a GrantRequest instance from bytes."""
        if len(data) != ctypes.sizeof(cls):
            raise ValueError(f"Incorrect data size for GrantRequest: got {len(data)}, expected {ctypes.sizeof(cls)}")
        return cls.from_buffer_copy(data)

    def get_signing_input(self) -> bytes:
        """Returns the bytes of the request excluding the signature field."""
        size_excluding_sig = ctypes.sizeof(self) - GRANT_SIGNATURE_LEN
        return b"BKGrantReq" + self.serialize()[:size_excluding_sig]

    def __repr__(self):
        return f"GrantRequest(version={self.version}," \
               f" device_id={bytes(self.device_id).hex()}," \
               f" challenge={bytes(self.challenge).hex()}," \
               f" action={GrantAction(self.action)}," \
               f" signature={bytes(self.signature).hex()})"


class Grant(ctypes.Structure):
    _pack_ = 1 # Ensure packed alignment
    _fields_ = [
        ("version", ctypes.c_uint8),
        ("serialized_request", ctypes.c_uint8 * ctypes.sizeof(GrantRequest)),
        ("app_signature", ctypes.c_uint8 * GRANT_SIGNATURE_LEN), # App Signature
        ("wsm_signature", ctypes.c_uint8 * GRANT_SIGNATURE_LEN), # WIK Signature
    ]

    def __init__(self, version: int = GRANT_PROTOCOL_VERSION,
                 serialized_request: bytes = b'\x00'*ctypes.sizeof(GrantRequest),
                 app_signature: bytes = b'\x00'*GRANT_SIGNATURE_LEN,
                 wsm_signature: bytes = b'\x00'*GRANT_SIGNATURE_LEN):
         super().__init__()
         self.version = version

         if not isinstance(serialized_request, bytes) or len(serialized_request) != ctypes.sizeof(GrantRequest):
             raise ValueError(f"serialized_request must be bytes of length {ctypes.sizeof(GrantRequest)}")
         self.serialized_request[:] = serialized_request

         if not isinstance(app_signature, bytes) or len(app_signature) != GRANT_SIGNATURE_LEN:
             raise ValueError(f"app_signature must be bytes of length {GRANT_SIGNATURE_LEN}")
         self.app_signature[:] = app_signature

         if not isinstance(wsm_signature, bytes) or len(wsm_signature) != GRANT_SIGNATURE_LEN:
             raise ValueError(f"wsm_signature must be bytes of length {GRANT_SIGNATURE_LEN}")
         self.wsm_signature[:] = wsm_signature


    def serialize(self) -> bytes:
        """Converts the ctypes Structure instance to bytes."""
        return bytes(self)

    @classmethod
    def deserialize(cls, data: bytes) -> 'Grant':
        """Creates a Grant instance from bytes."""
        if len(data) != ctypes.sizeof(cls):
            raise ValueError(f"Incorrect data size for Grant: got {len(data)}, expected {ctypes.sizeof(cls)}")
        return cls.from_buffer_copy(data)

    def __repr__(self):
        return f"Grant(version={self.version}," \
               f" serialized_request={bytes(self.serialized_request).hex()}," \
               f" app_signature={bytes(self.app_signature).hex()}," \
               f" wsm_signature={bytes(self.wsm_signature).hex()})"

    def get_wik_signing_input(self) -> bytes:
        """Returns the data that WIK signs: version + serialized_request + app_signature + label"""
        size_excluding_wsm_sig = ctypes.sizeof(self) - GRANT_SIGNATURE_LEN
        grant_part_bytes = self.serialize()[:size_excluding_wsm_sig]
        return b"BKGrant" + grant_part_bytes


@dataclass
class MockApp:
    """Mock app that can generate and manage app auth keys"""

    def __init__(self):
        # Generate a new app auth key pair
        self.app_auth_private_key = ec.generate_private_key(ec.SECP256K1())
        self.app_auth_public_key = self.app_auth_private_key.public_key()

    def get_compressed_public_key(self) -> bytes:
        """Returns the compressed public key (33 bytes) for provisioning"""
        return self.app_auth_public_key.public_bytes(Encoding.X962, PublicFormat.CompressedPoint)

    def sign_grant_request(self, grant_request: GrantRequest) -> bytes:
        """Signs the grant request core with app auth key"""
        # Build the request core (excluding signature)
        size_excluding_sig = ctypes.sizeof(grant_request) - GRANT_SIGNATURE_LEN
        request_core = grant_request.serialize()[:size_excluding_sig]

        # Sign with "BKAppBind" label
        signing_input = b"BKAppBind" + request_core

        # Sign with RFC6979 deterministic signature
        return _sign_deterministic(self.app_auth_private_key, signing_input)

    def create_rotation_signature(self, new_pubkey: bytes) -> bytes:
        """DEPRECATED: Signature no longer required for app auth key replacement.
        This method is kept for backwards compatibility but is not used."""
        if len(new_pubkey) != 33:
            raise ValueError("new_pubkey must be 33 bytes (compressed)")

        # Sign "BKAppRotate" || new_pubkey
        signing_input = b"BKAppRotate" + new_pubkey

        return _sign_deterministic(self.app_auth_private_key, signing_input)


@dataclass
class MockServer:
    # This comes from wallet/server/src/wsm/keys/test_integrity_key.b64
    WIK_DEV_PRIVATE_KEY = "ebdfc29b426cea1028c575775d3196e3293bb08e47942cea59930a1562bd86bc"
    WIK_DEV_PUBLIC_KEY = "03078451e0c1e12743d2fdd93ae7d03d5cf7813d2f612de10904e1c6a0b87f7071"

    def sign_grant_for_request(self, request: GrantRequest, app_signature: bytes,
                              verify_request_signature: bool = True,
                              hw_auth_pubkey: bytes = None,
                              verify_app_signature: bool = False,
                              app_pubkey: bytes = None) -> Grant:
        """
        Signs a grant for a request with both app and WIK signatures.

        Args:
            request: The grant request to sign
            app_signature: The app's signature over the request core
            verify_request_signature: Whether to verify the HW auth signature
            hw_auth_pubkey: HW auth public key (required if verifying)
            verify_app_signature: Whether to verify the app signature
            app_pubkey: App public key (required if verifying app signature)
        """
        if verify_request_signature:
            assert hw_auth_pubkey is not None, "hw_auth_pubkey is required to verify the request signature"
            print("Verifying request signature...")
            _verify(hw_auth_pubkey, request.signature, request.get_signing_input())
            print("Request signature verified")

        if verify_app_signature:
            assert app_pubkey is not None, "app_pubkey is required to verify the app signature"
            # Build request core for app signature verification
            size_excluding_sig = ctypes.sizeof(request) - GRANT_SIGNATURE_LEN
            request_core = request.serialize()[:size_excluding_sig]
            signing_input = b"BKAppBind" + request_core

            _verify(app_pubkey, app_signature, signing_input)
            print("App signature verified")

        grant = Grant(
            version=GRANT_PROTOCOL_VERSION,
            serialized_request=request.serialize(),
            app_signature=app_signature,
            wsm_signature=b'\x00'*GRANT_SIGNATURE_LEN
        )

        signing_input = grant.get_wik_signing_input()

        # RFC6979 + normalize to low-s value.
        wik_private_key = ec.derive_private_key(int(self.WIK_DEV_PRIVATE_KEY, 16), ec.SECP256K1())
        signature = _sign_deterministic(wik_private_key, signing_input)

        # Verify the WIK signature too
        _verify(bytes.fromhex(self.WIK_DEV_PUBLIC_KEY), signature, signing_input)

        grant.wsm_signature[:] = signature

        return grant


if __name__ == "__main__":
    # Create mock app and server
    app = MockApp()
    server = MockServer()

    # Create a grant request
    request = GrantRequest(action=GrantAction.ACTION_FINGERPRINT_RESET)

    # App signs the request
    app_signature = app.sign_grant_request(request)

    # Server creates grant with app signature
    grant = server.sign_grant_for_request(
        request,
        app_signature,
        verify_request_signature=False  # No HW key in this demo
    )

    print("App public key:", app.get_compressed_public_key().hex())
    print("Grant:", grant)
