#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
mkdir -p .local/logs
python3 scripts/generate-fixtures.py
nice -n 10 ./gradlew :core:test :app:assembleDebug :app:lintDebug
if [ "${1:-}" = '--device' ]; then
    trap 'bash scripts/emulator.sh stop >/dev/null 2>&1 || true' EXIT
    bash scripts/emulator.sh start
    # Every device action explicitly targets our private AVD, never a connected phone.
    nice -n 10 ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
    adb -s emulator-5580 install -r app/build/outputs/apk/debug/app-debug.apk
    adb -s emulator-5580 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
    adb -s emulator-5580 shell am instrument -w -r \
        cz.garon.pulselane.test/androidx.test.runner.AndroidJUnitRunner \
        | tee .local/logs/instrumentation.txt
    if ! grep -Eq '^OK \([0-9]+ tests?\)' .local/logs/instrumentation.txt; then
        echo 'Android tests did not report successful completion.' >&2
        exit 1
    fi
    launch_result="$(adb -s emulator-5580 shell am start -W -n cz.garon.pulselane/cz.garon.pulselane.MainActivity)"
    printf '%s\n' "$launch_result"
    if [[ "$launch_result" != *'Status: ok'* ]]; then
        echo 'App did not launch successfully; refusing to capture a misleading screenshot.' >&2
        exit 1
    fi
    sleep 1
    adb -s emulator-5580 exec-out screencap -p > .local/logs/app-screen.png
    # Exercise the requested responsive layout inside our AVD, without opening a window.
    adb -s emulator-5580 shell wm size 720x1600
    adb -s emulator-5580 shell wm density 320
    sleep 1
    adb -s emulator-5580 exec-out screencap -p > .local/logs/app-compact.png
    adb -s emulator-5580 shell wm size 1600x720
    sleep 1
    adb -s emulator-5580 exec-out screencap -p > .local/logs/app-landscape.png
    adb -s emulator-5580 shell wm size reset
    adb -s emulator-5580 shell wm density reset
fi
