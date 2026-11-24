#!/usr/bin/env python3
"""Update the single pinned Ubuntu apt snapshot line in the Android Dockerfile.

The Dockerfile must already contain exactly one single-line
ARG/ENV UBUNTU_APT_SNAPSHOT=YYYYMMDDT000000Z declaration. This script does not
add apt configuration or change package pins; those changes require separate review.
"""

import argparse
from datetime import datetime, timezone
from pathlib import Path
import re

DOCKERFILE = Path(__file__).resolve().with_name("Dockerfile")
ASSIGNMENT = re.compile(r"^(?:ARG|ENV) UBUNTU_APT_SNAPSHOT=([0-9]{8}T[0-9]{6}Z)$")
CANDIDATE = re.compile(r"^(?:ARG|ENV)\s+UBUNTU_APT_SNAPSHOT\s*=")


def parse_timestamp(value: str) -> datetime:
    if not re.fullmatch(r"[0-9]{8}T000000Z", value):
        raise ValueError("snapshot must have the form YYYYMMDDT000000Z")
    try:
        parsed = datetime.strptime(value, "%Y%m%dT%H%M%SZ").replace(tzinfo=timezone.utc)
    except ValueError as error:
        raise ValueError(f"invalid snapshot date: {value}") from error
    if parsed.strftime("%Y%m%dT%H%M%SZ") != value:
        raise ValueError(f"invalid snapshot date: {value}")
    if parsed > datetime.now(timezone.utc):
        raise ValueError("snapshot cannot be in the future")
    return parsed


def update(dockerfile: Path, value: str) -> bool:
    requested = parse_timestamp(value)
    text = dockerfile.read_text()
    lines = text.splitlines(keepends=True)
    matches = [(index, line) for index, line in enumerate(lines) if CANDIDATE.match(line)]
    if len(matches) != 1:
        raise ValueError(
            f"expected exactly one ARG or ENV UBUNTU_APT_SNAPSHOT= line in {dockerfile}; "
            f"found {len(matches)}"
        )
    index, line = matches[0]
    old = ASSIGNMENT.fullmatch(line.rstrip("\r\n"))
    if old is None:
        raise ValueError(f"malformed UBUNTU_APT_SNAPSHOT line in {dockerfile}: {line.strip()}")
    previous = parse_timestamp(old.group(1))
    if requested < previous:
        raise ValueError(f"refusing to roll back snapshot from {old.group(1)} to {value}")
    if requested == previous:
        print(f"Ubuntu apt snapshot already pinned to {value}")
        return False
    lines[index] = line.replace(old.group(1), value, 1)
    dockerfile.write_text("".join(lines))
    print(f"Updated Ubuntu apt snapshot from {old.group(1)} to {value}")
    return True


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("timestamp", help="UTC snapshot timestamp, YYYYMMDDT000000Z")
    parser.add_argument("--dockerfile", type=Path, default=DOCKERFILE, help="Dockerfile to update")
    args = parser.parse_args()
    try:
        update(args.dockerfile, args.timestamp)
    except (OSError, ValueError) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
