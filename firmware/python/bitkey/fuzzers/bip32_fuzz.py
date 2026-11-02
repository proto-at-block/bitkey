import hashlib
import random
import shlex
from subprocess import check_output

from bip32 import BIP32, HARDENED_INDEX
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import encode_dss_signature

from bitkey.btc import BIP32Key
from bitkey.comms import NFCTransaction, WalletComms
from bitkey.wallet import Wallet

# NOTE: This file implements a pretty hacky approach to on-target fuzzing. It works,
# but ideally we don't shell out like this.


def root_key():
    seed_hex = "000102030405060708090a0b0c0d0e0f000102030405060708090a0b0c0d0e0f"
    seed_bytes = bytes.fromhex(seed_hex)
    return BIP32.from_seed(seed_bytes)


def xpub_bytes(root: BIP32, path: str) -> bytes:
    """Returns the raw (non-base58) serialized xpub at path."""
    return BIP32.from_xpub(root.get_xpub_from_path(path)).get_xpub_bytes()


def fuzz_test():
    root = root_key()
    derivation_path = "m/0'"
    i = 0
    while i < 32:
        child = random.randint(0, HARDENED_INDEX - 1)
        if bool(random.getrandbits(1)):
            derivation_path += f"/{child}'"
        else:
            derivation_path += f"/{child}"

        print(f"{i}: {derivation_path}")
        result = check_output(
            shlex.split(f"python -m python.bitkey.cli derive --network BITCOIN --path {derivation_path}", posix=False)).strip().decode('ascii')
        i += 1

        compare = xpub_bytes(root, derivation_path).hex()
        assert result == compare, f"{result} != {compare}"


def test():
    # Check a specific path
    derivation_path = "m/0'/756/769/264/512/718'/961'/638'/414/842/436'/796/907'/290/853'/136'/785'/835/119/800'/167/223/646"

    result = check_output(
        shlex.split(f"python -m python.bitkey.cli derive --network BITCOIN --path {derivation_path}", posix=False)).strip().decode('ascii')

    compare = xpub_bytes(root_key(), derivation_path).hex()

    print("mine: " + result)
    print("theirs: " + compare)
    assert (result == compare)


def sign_verify(wallet: Wallet):
    path = []

    i = 0
    while i < 32:
        message = b"hello"
        digest = hashlib.sha256(message).digest()

        path.append(random.randint(0, HARDENED_INDEX - 1))

        rsp = wallet.derive(0, path).derive_rsp
        print(rsp)
        pubkey = BIP32Key(rsp.descriptor.bare_bip32_key)

        signature = wallet.derive_and_sign(
            digest, path).derive_and_sign_rsp.signature

        public_key = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256K1(), pubkey.key_data)
        assert len(signature) == 64, f"expected 64-byte signature, got {len(signature)}"
        der_signature = encode_dss_signature(
            int.from_bytes(signature[:32], 'big'), int.from_bytes(signature[32:], 'big'))

        # Raises InvalidSignature on mismatch
        public_key.verify(der_signature, message, ec.ECDSA(hashes.SHA256()))
        print(f'ok {i}')

        i += 1


if __name__ == "__main__":
    wallet = Wallet(WalletComms(NFCTransaction()))
    # fuzz_test()
    # test(wallet)
    sign_verify(wallet)
