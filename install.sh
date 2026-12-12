#!/usr/bin/env bash
# Keep the original entry point. Both scripts perform the same preflight.
set -euo pipefail
cd -- "$(dirname -- "$(readlink -f -- "$0")")"
exec bash ./bootstrap.sh "$@"
