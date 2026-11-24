"""Render the shared app/W3 supported computation bound, not a protocol limit."""
import json
import sys
from pathlib import Path


limits = json.loads(Path(sys.argv[1]).read_text())
maximum = limits["max_supported_window"]
if type(maximum) is not int or not 1 <= maximum <= 1 << 31:
    raise ValueError("max_supported_window must be a positive non-hardened count")
Path(sys.argv[2]).write_text(
    "// Generated from core/crypto/change_commitment_limits.json. Do not edit.\n"
    "#pragma once\n"
    f"#define CHANGE_COMMITMENT_MAX_SUPPORTED_WINDOW {maximum}u\n"
)
