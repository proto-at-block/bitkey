#!/usr/bin/env python3
"""Verify the SQLite implementation in every BDK binary shipped by the app."""

from pathlib import Path
import re
import struct
import sys


ROOT = Path(__file__).resolve().parent
SOURCE_ID = b"2026-10-16 14:45:20 555e07ef33f69a0957d24d8e555b702464a131d6f1607f4c3c1e4551e8e6ca76"
ARTIFACTS = [
    "bdk-ffi/libs/android/arm64-v8a/libbdk.so",
    "bdk-ffi/libs/android/armeabi-v7a/libbdk.so",
    "bdk-ffi/libs/android/x86/libbdk.so",
    "bdk-ffi/libs/android/x86_64/libbdk.so",
    "bdk-ffi/libs/ios/iosArm64/libbdk.a",
    "bdk-ffi/libs/ios/iosSimulatorArm64/libbdk.a",
    "bdk-ffi/libs/macos/arm64/libbdk.dylib",
    "bdk-ffi/libs/linux/x86_64/libbdk.so",
    "../third_party/spm/bdk-swift-legacy/Artifacts/bdkFFILegacy.xcframework/ios-arm64/libbdkffi_legacy.a",
    "../third_party/spm/bdk-swift-legacy/Artifacts/bdkFFILegacy.xcframework/ios-arm64_x86_64-simulator/libbdkffi_legacy.a",
]


def slices(data):
    """Check each architecture in universal Mach-O archives independently."""
    formats = {
        b"\xca\xfe\xba\xbe": (">", "iiIII"),
        b"\xbe\xba\xfe\xca": ("<", "iiIII"),
        b"\xca\xfe\xba\xbf": (">", "iiQQII"),
        b"\xbf\xba\xfe\xca": ("<", "iiQQII"),
    }
    if data[:4] not in formats:
        return [("", data)]
    endian, entry = formats[data[:4]]
    count = struct.unpack_from(endian + "I", data, 4)[0]
    result = []
    for index in range(count):
        cpu, _, offset, size, *_ = struct.unpack_from(
            endian + entry, data, 8 + index * struct.calcsize(endian + entry)
        )
        if offset + size > len(data):
            raise ValueError("universal archive slice exceeds the file size")
        result.append((f" (CPU {cpu:#x})", data[offset:offset + size]))
    if not result:
        raise ValueError("universal archive contains no architecture slices")
    return result


def main():
    failures = []
    for relative_path in ARTIFACTS:
        path = ROOT / relative_path
        data = path.read_bytes()
        if data.startswith(b"version https://git-lfs.github.com/spec/v1"):
            failures.append(f"{relative_path}: Git LFS content must be downloaded")
        else:
            for architecture, contents in slices(data):
                source_ids = set(re.findall(rb"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} [0-9a-f]{64}", contents))
                if source_ids != {SOURCE_ID} or b"3.54.1" not in contents:
                    failures.append(f"{relative_path}{architecture}: missing or stale SQLite source ID")
                else:
                    print(f"SQLite 3.54.1: {relative_path}{architecture}")
    for failure in failures:
        print(failure, file=sys.stderr)
    return bool(failures)


if __name__ == "__main__":
    sys.exit(main())
