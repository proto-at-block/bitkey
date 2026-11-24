#!/usr/bin/env python3
"""Generate BKCC1 vectors with an independent, standard-library-only reference."""

import hashlib
import hmac
import json
from pathlib import Path

P = 2**256 - 2**32 - 977
Q = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141
G = (
    0x79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798,
    0x483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8,
)
TAG = b"BKCC1"


def sha(data):
    return hashlib.sha256(data).digest()


def be32(n):
    return n.to_bytes(32, "big")


def add(a, b):
    if a is None:
        return b
    if b is None:
        return a
    x, y = a
    u, v = b
    if x == u and (y + v) % P == 0:
        return None
    slope = (3 * x * x * pow(2 * y, -1, P) if a == b else (v - y) * pow(u - x, -1, P)) % P
    r = (slope * slope - x - u) % P
    return r, (slope * (x - r) - y) % P


def pubkey(secret):
    point, power = None, G
    while secret:
        if secret & 1:
            point = add(point, power)
        power = add(power, power)
        secret >>= 1
    x, y = point
    return bytes([2 | (y & 1)]) + be32(x)


def fingerprint(public):
    return hashlib.new("ripemd160", sha(public)).digest()[:4]


def master(seed, coin):
    digest = hmac.digest(b"Bitcoin seed", seed, "sha512")
    return int.from_bytes(digest[:32], "big"), digest[32:], 0, bytes(4), 0, coin


def derive(key, index):
    secret, chain, depth, _, _, coin = key
    public = pubkey(secret)
    data = b"\x00" + be32(secret) if index >= 2**31 else public
    digest = hmac.digest(chain, data + index.to_bytes(4, "big"), "sha512")
    step = int.from_bytes(digest[:32], "big")
    assert 0 < step < Q
    child = (secret + step) % Q
    assert child != 0
    return (child, digest[32:], depth + 1, fingerprint(public), index, coin), step


def path(key, indexes):
    total = 0
    for index in indexes:
        key, step = derive(key, index)
        total = (total + step) % Q
        assert total != 0
    return key, total


def xpub(key):
    secret, chain, depth, parent, index, coin = key
    version = bytes.fromhex("0488b21e" if coin == 0 else "043587cf")
    return version + bytes([depth]) + parent + index.to_bytes(4, "big") + chain + pubkey(secret)


def node(a, b):
    return sha(TAG + b"\x01" + a + b)


def root(leaves):
    if len(leaves) == 1:
        return leaves[0]
    split = 1 << ((len(leaves) - 1).bit_length() - 1)
    return node(root(leaves[:split]), root(leaves[split:]))


def proof(leaves, position):
    if len(leaves) == 1:
        return []
    split = 1 << ((len(leaves) - 1).bit_length() - 1)
    if position < split:
        return proof(leaves[:split], position) + [root(leaves[split:])]
    return proof(leaves[split:], position - split) + [root(leaves[:split])]


def case(name, coin, hw_account, start, count, positions=None):
    account = [84 + 2**31, coin + 2**31, 2**31]
    app, _ = path(master(bytes([3]) * 32, coin), account)
    hardware, _ = path(master(bytes([1]) * 32, coin), account[:2] + [hw_account + 2**31])
    server = master(bytes([2]) * 32, coin)
    bases = [app, hardware, server]
    prefixes = [path(app, [1]), path(hardware, [1]), path(server, [84, coin, 0, 1])]
    context_preimage = TAG + b"\x02" + b"".join(pubkey(k[0]) for k in bases)
    context = sha(context_preimage)
    leaves, triples = [], []
    for index in range(start, start + count):
        triple = []
        for branch, prefix in prefixes:
            data = pubkey(branch[0]) + index.to_bytes(4, "big")
            step = int.from_bytes(hmac.digest(branch[1], data, "sha512")[:32], "big")
            assert 0 < step < Q
            total = (prefix + step) % Q
            assert total != 0
            triple.append(be32(total))
        triples.append(triple)
        leaves.append(sha(TAG + b"\x00" + context + b"".join(triple)))
    outputs = []
    for position in range(count) if positions is None else positions:
        triple = triples[position]
        keys = sorted(pubkey((base[0] + int.from_bytes(t, "big")) % Q) for base, t in zip(bases, triple))
        witness = b"\x52" + b"".join(b"\x21" + key for key in keys) + b"\x53\xae"
        siblings = proof(leaves, position)
        outputs.append({
            "index": start + position,
            "tweaks": [t.hex() for t in triple],
            "leaf_preimage": (TAG + b"\x00" + context + b"".join(triple)).hex(),
            "witness_script": witness.hex(),
            "script_pubkey": (b"\x00\x20" + sha(witness)).hex(),
            "proof": (b"\x01" + position.to_bytes(4, "little") + b"".join(siblings)).hex(),
        })
    split = 1 << ((count - 1).bit_length() - 1) if count > 1 else 0
    root_preimage = TAG + b"\x01" + root(leaves[:split]) + root(leaves[split:]) if split else None
    return {
        "name": name,
        "coin_type": coin,
        "hardware_account": hw_account,
        "range_start": start,
        "range_count": count,
        "base_xpubs": [xpub(key).hex() for key in bases],
        "base_public_keys": [pubkey(key[0]).hex() for key in bases],
        "base_chaincodes": [key[1].hex() for key in bases],
        "prefix_public_keys": [pubkey(key[0]).hex() for key, _ in prefixes],
        "prefix_chaincodes": [key[1].hex() for key, _ in prefixes],
        "prefix_tweaks": [be32(t).hex() for _, t in prefixes],
        "context_preimage": context_preimage.hex(),
        "context": context.hex(),
        "leaves": [leaf.hex() for leaf in leaves],
        "root": root(leaves).hex(),
        "root_preimage": None if root_preimage is None else root_preimage.hex(),
        "outputs": outputs,
    }


def scalar_case(name, prefix, step, result=None, base_secret=None):
    return {
        "name": name,
        "prefix": be32(prefix).hex(),
        "step": be32(step).hex(),
        "result": None if result is None else be32(result).hex(),
        "base_secret": None if base_secret is None else be32(base_secret).hex(),
    }


def generate():
    repeated = sha(b"repeated leaf")
    repeated_leaves = [repeated] * 3
    return {
        "leaf_version": 1,
        "proof_codec_version": 1,
        "cases": [
            case("mainnet_zero_start", 0, 0, 0, 2),
            case("mainnet_nonzero_start", 0, 0, 7, 5),
            case("testnet_recovered_hardware", 1, 7, 19, 7),
            case("maximum_normal_index_singleton", 1, 0, 2**31 - 1, 1),
            case("multibyte_position", 0, 0, 1000, 257, [0, 1, 255, 256]),
        ],
        "scalar_cases": [
            scalar_case("leading_zero", 1, 1, 2),
            scalar_case("modular_wrap", Q - 2, 3, 1),
            scalar_case("step_zero", 1, 0),
            scalar_case("step_order", 1, Q),
            scalar_case("step_above_order", 1, Q + 1),
            scalar_case("step_maximum", 1, 2**256 - 1),
            scalar_case("cumulative_zero", Q - 1, 1),
            scalar_case("terminal_infinity", 1, Q - 3, Q - 2, 2),
        ],
        "repeated_leaves": {
            "leaf": repeated.hex(),
            "root": root(repeated_leaves).hex(),
            "proofs": [(b"\x01" + i.to_bytes(4, "little") + b"".join(proof(repeated_leaves, i))).hex() for i in range(3)],
        },
    }


if __name__ == "__main__":
    output = Path(__file__).with_name("change_commitment.json")
    output.write_text(json.dumps(generate(), indent=2) + "\n")
