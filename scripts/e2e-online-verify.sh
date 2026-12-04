#!/usr/bin/env bash
# Step 13B verification entry point. Run without arguments to list the probes offline.
set -euo pipefail
script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
exec python3 "$script_dir/verify-public-release.py" "$@"
