#!/usr/bin/env bash
set -euo pipefail
umask 077
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
exec python3 "$PULSE_ROOT/scripts/package-private.py" "$@"
