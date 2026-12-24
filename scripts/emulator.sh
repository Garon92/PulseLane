#!/usr/bin/env bash
set -euo pipefail
action="${1:-start}"
[ "$#" -eq 0 ] || shift
compact=0
require_new=0
owner_token=""
boot_timeout=180
boot_timeout_set=0
usage() { echo 'Usage: scripts/emulator.sh start [--compact] [--boot-timeout 180..600] [--require-new] [--owner-token TOKEN] | stop|owned [--owner-token TOKEN]'; }
case "$action" in --help|-h) usage; exit 0 ;; start|stop|owned) ;; *) usage >&2; exit 2 ;; esac
while [ "$#" -gt 0 ]; do
    case "$1" in
        --compact) [ "$compact" = 0 ] || { echo 'Duplicate --compact' >&2; exit 2; }; compact=1; shift ;;
        --require-new) [ "$require_new" = 0 ] || { echo 'Duplicate --require-new' >&2; exit 2; }; require_new=1; shift ;;
        --boot-timeout)
            [ "$#" -ge 2 ] && [ "$boot_timeout_set" = 0 ] || { echo 'Missing or duplicate boot timeout' >&2; exit 2; }
            [[ "$2" =~ ^[1-6][0-9]{2}$ ]] && [ "$2" -ge 180 ] && [ "$2" -le 600 ] || {
                echo 'Boot timeout must be an integer from 180 to 600 seconds.' >&2; exit 2
            }
            boot_timeout="$2"; boot_timeout_set=1; shift 2 ;;
        --owner-token)
            [ "$#" -ge 2 ] && [ -z "$owner_token" ] || { echo 'Missing or duplicate owner token' >&2; exit 2; }
            owner_token="$2"; shift 2
            [[ "$owner_token" =~ ^[a-f0-9]{32}$ ]] || { echo 'Invalid owner token' >&2; exit 2; } ;;
        --help|-h) usage; exit 0 ;;
        *) echo "Unknown option: $1" >&2; exit 2 ;;
    esac
done
if [ "$action" != start ] && { [ "$compact" = 1 ] || [ "$require_new" = 1 ] || [ "$boot_timeout_set" = 1 ]; }; then
    echo '--compact, --require-new and --boot-timeout apply only to start.' >&2; exit 2
fi
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
mkdir -p .local/logs
serial=emulator-5580
owned_process() {
    [ -f .local/emulator.pid ] || return 1
    local pid command_line avd_pattern port_pattern window_pattern audio_pattern
    pid="$(cat .local/emulator.pid)"
    [[ "$pid" =~ ^[0-9]+$ ]] || return 1
    command_line="$(ps -p "$pid" -o command= 2>/dev/null)" || return 1
    avd_pattern='(^|[[:space:]])-avd[[:space:]]+pulselane_api35([[:space:]]|$)'
    port_pattern='(^|[[:space:]])-port[[:space:]]+5580([[:space:]]|$)'
    window_pattern='(^|[[:space:]])-no-window([[:space:]]|$)'
    audio_pattern='(^|[[:space:]])-no-audio([[:space:]]|$)'
    [[ "$command_line" == *"$ANDROID_HOME/emulator/"* && "$command_line" =~ $avd_pattern && \
       "$command_line" =~ $port_pattern && "$command_line" =~ $window_pattern && "$command_line" =~ $audio_pattern ]]
}
serial_present() {
    local devices
    devices="$(python3 -c 'import subprocess, sys; print(subprocess.run(sys.argv[1:], timeout=5, check=True, capture_output=True, text=True).stdout, end="")' adb devices)" || {
        echo 'Cannot inspect emulator serials; refusing a lifecycle action.' >&2; exit 1
    }
    printf '%s\n' "$devices" | awk '{print $1}' | grep -Fxq "$serial"
}
helper=(python3 scripts/emulator-compact-check.py)
if [ "$action" = owned ]; then
    if [ -n "$owner_token" ]; then "${helper[@]}" owned --token "$owner_token"; else "${helper[@]}" owned; fi
    exit $?
fi
# Serialize start/stop; never break a lock held by an unknown process.
mkdir .local/emulator-control.lock 2>/dev/null || {
    echo 'Emulator lifecycle lock exists: .local/emulator-control.lock (see its pid file).' >&2
    echo 'Do not remove a live lock. After confirming its process is gone, inspect emulator-owner.json before manually removing a stale lock.' >&2
    exit 1
}
printf '%s\n' "$$" > .local/emulator-control.lock/pid
started_here=0
cleanup() {
    local result=$?
    trap - EXIT
    if [ "$result" -ne 0 ] && [ "$started_here" = 1 ]; then
        if [ -f .local/emulator-owner.json ]; then
            "${helper[@]}" diagnose --token "$owner_token" || echo 'Could not collect all pre-stop diagnostics.' >&2
            "${helper[@]}" stop --token "$owner_token" || echo 'Owned cleanup failed; owner record/backups retained.' >&2
        else
            # Registration can fail after spawn; abort only this shell's new direct child.
            "${helper[@]}" abort --token "$owner_token" --pid "$launch_pid" --profile "$profile" || echo 'Unregistered child cleanup failed; inspect PID and backup.' >&2
        fi
    fi
    rm -f .local/emulator-control.lock/pid
    rmdir .local/emulator-control.lock
    exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP
case "$action" in
    start)
        if owned_process || serial_present; then
            if [ "$require_new" = 1 ] || [ -n "$owner_token" ]; then
                echo 'This run requires a new emulator; refusing to reuse an existing process/serial.' >&2; exit 1
            fi
            if owned_process; then
                if [ -f .local/emulator-owner.json ]; then "${helper[@]}" owned; fi
                command_line="$(ps -p "$(cat .local/emulator.pid)" -o command=)"
                if { [ "$compact" = 1 ] && [[ "$command_line" != *'-lcd-scaling-factor 0.5'* ]]; } || \
                   { [ "$compact" = 0 ] && [[ "$command_line" == *'-lcd-scaling-factor'* ]]; }; then
                    echo 'Existing emulator profile differs; refusing reuse.' >&2; exit 1
                fi
            fi
            if owned_process && [ "$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; then
                echo "$serial is already running with this project's silent flags."
                exit 0
            fi
            echo "Port 5580 belongs to another or unready emulator; refusing to reuse it." >&2
            exit 1
        fi
        if [ -f .local/emulator-owner.json ]; then
            # Refuse a new launch until an earlier run's pending restoration is complete.
            "${helper[@]}" stop
        fi
        owner_token="${owner_token:-$(python3 -c 'import uuid; print(uuid.uuid4().hex)')}"
        run_dir=".local/emulator-runs/$owner_token"
        mkdir -p .local/emulator-runs
        mkdir "$run_dir"
        profile=standard
        log=.local/logs/emulator.log
        emulator_args=(-avd pulselane_api35 -port 5580 -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader -cores 2 -memory 2048)
        if [ "$compact" = 1 ]; then
            profile=compact
            log="$run_dir/emulator.log"
            "${helper[@]}" backup --token "$owner_token"
            # This AVD retains config.ini resolution with scaling alone; numeric skin
            # explicitly sets the framebuffer while scaling supplies the density.
            emulator_args+=(-skin 540x1200 -lcd-scaling-factor 0.5)
        fi
        # No priority changes: same nice, cores, requested RAM, hidden window and disabled audio.
        nohup nice -n 10 "$ANDROID_HOME/emulator/emulator" "${emulator_args[@]}" > "$log" 2>&1 < /dev/null &
        launch_pid=$!
        started_here=1
        echo "$launch_pid" > .local/emulator.pid
        "${helper[@]}" register --token "$owner_token" --profile "$profile" --pid "$launch_pid" --boot-timeout "$boot_timeout"
        "${helper[@]}" ready --token "$owner_token"
        # As a player does once: confirm the system's full-screen hint, whose window would take focus and pause test runs.
        adb -s "$serial" shell settings put secure immersive_mode_confirmations confirmed
        echo "$serial ready, windowless and silent ($profile). Evidence: $run_dir; log: $log"
        ;;
    stop)
        if [ -f .local/emulator-owner.json ] || [ -n "$owner_token" ]; then
            if [ -n "$owner_token" ]; then "${helper[@]}" stop --token "$owner_token"; else "${helper[@]}" stop; fi
        elif owned_process; then
            if adb -s "$serial" get-state >/dev/null 2>&1; then
                adb -s "$serial" emu kill
            else
                kill "$(cat .local/emulator.pid)"
            fi
        elif serial_present; then
            echo 'Refusing to stop an emulator not started by this project.' >&2
            exit 1
        fi
        ;;
esac
