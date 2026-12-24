#!/usr/bin/env bash
# Host mapper lab (task 1.3): builds :lab with two workers and runs it from the
# project root. Output goes under .local/lab/ by default. No emulator, no audio playback.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
nice -n 10 ./gradlew --offline --max-workers=2 --no-parallel -q :lab:installDist
exec nice -n 10 lab/build/install/lab/bin/lab "$@"
