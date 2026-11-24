#!/usr/bin/env bash
set -euo pipefail

# Preserve Cargo's target-specific flags, including Android's 16 KB page alignment.
# Only add source-path remapping to keep developer home paths out of shipped binaries.
repo_root="${BDK_REMAP_ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
exec "$@" \
  "--remap-path-prefix=$HOME=/build/home" \
  "--remap-path-prefix=$repo_root=/build/wallet"
