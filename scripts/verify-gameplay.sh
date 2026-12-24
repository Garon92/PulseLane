#!/usr/bin/env bash
set -euo pipefail
skip_build=0
compact=0
require_installed_target=0
boot_timeout=180
boot_timeout_set=0
install_timeout=60
install_timeout_set=0
suite=gameplay
suite_set=0
while [ "$#" -gt 0 ]; do
    case "$1" in
        --skip-build) [ "$skip_build" = 0 ] || { echo 'Duplicate --skip-build' >&2; exit 2; }; skip_build=1; shift ;;
        --compact) [ "$compact" = 0 ] || { echo 'Duplicate --compact' >&2; exit 2; }; compact=1; shift ;;
        --require-installed-target) [ "$require_installed_target" = 0 ] || { echo 'Duplicate --require-installed-target' >&2; exit 2; }; require_installed_target=1; shift ;;
        --suite)
            [ "$#" -ge 2 ] && [ "$suite_set" = 0 ] || { echo 'Missing or duplicate suite' >&2; exit 2; }
            case "$2" in gameplay|imports|records|maps|map-ui|frames|pause|pause-seek|pcm-cache|pcm-compatibility|pcm-output|pcm-output-high-rate|pcm-fractional|pcm-formats|pcm-player|pcm-guarded|pcm-silent|pcm-game-pause|pcm-game-end|pcm-game-silent-end|pcm-app-compatibility|pcm-startup|lifecycle|ui) suite="$2" ;; *) echo 'Suite must be gameplay, imports, records, maps, map-ui, frames, pause, pause-seek, pcm-cache, pcm-compatibility, pcm-output, pcm-output-high-rate, pcm-fractional, pcm-formats, pcm-player, pcm-guarded, pcm-silent, pcm-game-pause, pcm-game-end, pcm-game-silent-end, pcm-app-compatibility, pcm-startup, lifecycle or ui.' >&2; exit 2 ;; esac
            suite_set=1; shift 2 ;;
        --boot-timeout)
            [ "$#" -ge 2 ] && [ "$boot_timeout_set" = 0 ] || { echo 'Missing or duplicate boot timeout' >&2; exit 2; }
            [[ "$2" =~ ^[1-6][0-9]{2}$ ]] && [ "$2" -ge 180 ] && [ "$2" -le 600 ] || {
                echo 'Boot timeout must be an integer from 180 to 600 seconds.' >&2; exit 2
            }
            boot_timeout="$2"; boot_timeout_set=1; shift 2 ;;
        --install-timeout)
            [ "$#" -ge 2 ] && [ "$install_timeout_set" = 0 ] || { echo 'Missing or duplicate install timeout' >&2; exit 2; }
            [[ "$2" =~ ^[1-9][0-9]{1,2}$ ]] && [ "$2" -ge 60 ] && [ "$2" -le 180 ] || {
                echo 'Install timeout must be an integer from 60 to 180 seconds.' >&2; exit 2
            }
            install_timeout="$2"; install_timeout_set=1; shift 2 ;;
        --help|-h) echo 'Usage: scripts/verify-gameplay.sh [--suite gameplay|imports|records|maps|map-ui|frames|pause|pause-seek|pcm-cache|pcm-compatibility|pcm-output|pcm-output-high-rate|pcm-fractional|pcm-formats|pcm-player|pcm-guarded|pcm-silent|pcm-game-pause|pcm-game-end|pcm-game-silent-end|pcm-app-compatibility|pcm-startup|lifecycle|ui] [--skip-build] [--compact] [--boot-timeout 180..600] [--install-timeout 60..180] [--require-installed-target]';
            echo '  --require-installed-target  Refuse both APK installs if the target package is not already registered.'; exit 0 ;;
        *) echo "Unknown option: $1. Use --help for supported options." >&2; exit 2 ;;
    esac
done
if { [ "$suite" = ui ] || [ "$suite" = lifecycle ] || [ "$suite" = map-ui ] || [ "$suite" = frames ] || [ "$suite" = pause ] || [ "$suite" = pause-seek ] || [ "$suite" = pcm-player ] || [ "$suite" = pcm-output ] || [ "$suite" = pcm-output-high-rate ] || [ "$suite" = pcm-startup ] || [ "$suite" = pcm-guarded ] || [ "$suite" = pcm-silent ] || [ "$suite" = pcm-game-pause ] || [ "$suite" = pcm-game-end ] || [ "$suite" = pcm-game-silent-end ] || [ "$suite" = pcm-app-compatibility ]; } && [ "$compact" = 0 ]; then
    echo 'UI/lifecycle/frame/pause tests require the owned compact profile: add --compact.' >&2
    exit 2
fi
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
mkdir -p .local/logs
if [ "$skip_build" = 0 ]; then
    nice -n 10 ./gradlew --max-workers=2 --no-parallel :core:test :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
fi
test -s app/build/outputs/apk/debug/app-debug.apk
test -s app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
serial=emulator-5580
owner_token="$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
run_dir=".local/gameplay-runs/$owner_token"
instrumentation_log="$run_dir/instrumentation.txt"
instrumentation_started=0
profile=standard
[ "$compact" = 0 ] || profile=compact
python3 scripts/export-calibration-evidence.py prepare --token "$owner_token" --profile "$profile" --boot-timeout "$boot_timeout" --suite "$suite"
cleanup() {
    local result=$?
    local original_result=$result
    trap - EXIT
    if [ "$result" -ne 0 ] && bash scripts/emulator.sh owned --owner-token "$owner_token"; then
        if [ "$instrumentation_started" = 1 ]; then
            # A timed-out adb client may leave guest instrumentation running.
            python3 -c 'import subprocess, sys; subprocess.run(sys.argv[1:], timeout=15, check=True)' \
                adb -s "$serial" shell am force-stop cz.garon.pulselane || true
        fi
        python3 -c 'import subprocess, sys; subprocess.run(sys.argv[1:], timeout=15, check=True)' \
            adb -s "$serial" logcat -d -t 1500 > "$run_dir/failure-logcat.txt" 2>&1 || true
    fi
    if [ "$suite" = ui ]; then
        # Stop any writer before reading partial evidence or restoring guest font_scale.
        if ! python3 scripts/export-calibration-evidence.py quiesce-ui --token "$owner_token" --suite ui; then
            echo 'UI instrumentation could not be confirmed stopped; font restoration will refuse an unsafe write.' >&2
            [ "$result" -ne 0 ] || result=1
        fi
    fi
    export_args=(export --token "$owner_token" --run-exit "$original_result" --suite "$suite")
    [ "$instrumentation_started" = 0 ] || export_args+=(--instrumentation-started)
    if ! python3 scripts/export-calibration-evidence.py "${export_args[@]}"; then
        if [ "$suite" = gameplay ]; then
            echo 'Calibration evidence export is incomplete; inspect this run directory.' >&2
        else
            echo 'Requested suite evidence export is incomplete; inspect this run directory.' >&2
        fi
        [ "$result" -ne 0 ] || result=1
    fi
    if [ "$suite" = ui ]; then
        if ! python3 scripts/export-calibration-evidence.py restore-font --token "$owner_token" --suite ui; then
            echo 'Owned UI font restoration failed; inspect run evidence.' >&2
            [ "$result" -ne 0 ] || result=1
        fi
    fi
    if ! bash scripts/emulator.sh stop --owner-token "$owner_token"; then
        echo 'Owned emulator cleanup/restoration failed; retained owner record and backups need review.' >&2
        [ "$result" -ne 0 ] || result=1
    fi
    exit "$result"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP
# Requiring a new instance prevents a refused start from cleaning up an older AVD.
# Only this guarded entry point enables tests which actually play native Android audio.
start_args=(start --require-new --owner-token "$owner_token" --boot-timeout "$boot_timeout")
[ "$compact" = 0 ] || start_args+=(--compact)
bash scripts/emulator.sh "${start_args[@]}"
if [ "$require_installed_target" = 1 ]; then
    python3 - "$run_dir" "$serial" <<'PY'
from pathlib import Path
import json
import re
import subprocess
import sys
import time

command = ['adb', '-s', sys.argv[2], 'shell', 'pm', 'path', 'cz.garon.pulselane']
evidence = {'required': True, 'command': command, 'passed': False,
            'started_wall_time': time.time(), 'userdata_integrity_verified': False}
try:
    result = subprocess.run(command, capture_output=True, text=True, timeout=10)
    lines = result.stdout.strip().splitlines()
    evidence.update(returncode=result.returncode, stdout=result.stdout[-8192:], stderr=result.stderr[-2048:])
    evidence['passed'] = result.returncode == 0 and len(lines) == 1 and bool(
        re.fullmatch(r'package:/\S+', lines[0]))
except (subprocess.SubprocessError, OSError) as error:
    evidence['error'] = f'{type(error).__name__}: {error}'
evidence['finished_wall_time'] = time.time()
path = Path(sys.argv[1]) / 'installed-target-guard.json'
path.write_text(json.dumps(evidence, indent=2) + '\n')
if not evidence['passed']:
    print(f'Target package registration is absent or could not be verified; refusing both APK installs. Evidence: {path}', file=sys.stderr)
    raise SystemExit(1)
print(f'Target package registration verified before installation; userdata integrity is not verified. Evidence: {path}')
PY
fi
install_apk() {
    python3 - "$run_dir" "$serial" "$install_timeout" "$1" <<'PY'
from pathlib import Path
import json
import subprocess
import sys
import time

folder, serial, budget, phase = Path(sys.argv[1]), sys.argv[2], int(sys.argv[3]), sys.argv[4]
assert phase in ('app', 'tests') and 60 <= budget <= 180
command = ['adb', '-s', serial, 'install', '-r', str(folder / 'apks' / f'{phase}.apk')]
started = time.monotonic()
evidence = {'phase': phase, 'command': command, 'budget_seconds': budget,
            'started_wall_time': time.time(), 'passed': False, 'client_timed_out': False}
try:
    result = subprocess.run(command, capture_output=True, text=True, timeout=budget)
    evidence.update(returncode=result.returncode, stdout=result.stdout[-8192:], stderr=result.stderr[-8192:])
    evidence['passed'] = result.returncode == 0 and 'Success' in result.stdout.splitlines()
except subprocess.TimeoutExpired as error:
    def tail(value):
        if isinstance(value, bytes):
            value = value.decode('utf-8', errors='replace')
        return (value or '')[-8192:]
    evidence.update(client_timed_out=True, guest_install_outcome_unknown=True,
                    stdout=tail(error.stdout), stderr=tail(error.stderr), error='adb client timed out; this does not prove rollback')
except OSError as error:
    evidence['error'] = f'{type(error).__name__}: {error}'
evidence.update(elapsed_seconds=time.monotonic() - started, finished_wall_time=time.time())
path = folder / f'{phase}-install.json'
path.write_text(json.dumps(evidence, indent=2) + '\n')
print(f'{phase} install evidence: {path}; passed={evidence["passed"]}', flush=True)
if not evidence['passed']:
    raise SystemExit(1)
PY
}
install_apk app
install_apk tests
case "$suite" in
    gameplay) test_args=(-e silentAudioTests true -e class cz.garon.pulselane.GameAudioPlayerTest,cz.garon.pulselane.GameFlowInstrumentedTest,cz.garon.pulselane.ScoreStoreInstrumentedTest,cz.garon.pulselane.GameCalibrationInstrumentedTest) ;;
    imports) test_args=(-e class cz.garon.pulselane.ImportInstrumentedTest) ;;
    records) test_args=(-e class cz.garon.pulselane.ScoreStoreInstrumentedTest,cz.garon.pulselane.ScoreStorePublicationInstrumentedTest) ;;
    maps) test_args=(-e class cz.garon.pulselane.MapHistoryInstrumentedTest) ;;
    map-ui) test_args=(-e silentAudioTests true -e mapUiQa true -e mapUiOwnerToken "$owner_token" -e class cz.garon.pulselane.MapHistoryUiInstrumentedTest) ;;
    frames) test_args=(-e silentAudioTests true -e frameMetricsQa true -e frameMetricsOwnerToken "$owner_token" -e class cz.garon.pulselane.GameFrameMetricsInstrumentedTest) ;;
    pause) test_args=(-e silentAudioTests true -e pauseBoundaryQa true -e pauseBoundaryOwnerToken "$owner_token" -e class cz.garon.pulselane.GamePauseBoundaryInstrumentedTest) ;;
    pause-seek) test_args=(-e silentAudioTests true -e pauseSeekQa true -e class cz.garon.pulselane.GamePauseSeekInstrumentedTest) ;;
    pcm-cache) test_args=(-e pcmFileQa true -e class cz.garon.pulselane.PcmAudioFileInstrumentedTest) ;;
    pcm-compatibility) test_args=(-e pcmCompatibilityQa true -e pcmCompatibilityOwnerToken "$owner_token" -e class cz.garon.pulselane.PlayablePcmDecoderInstrumentedTest) ;;
    pcm-output) test_args=(-e silentAudioTests true -e pcmOutputQa true -e pcmOutputOwnerToken "$owner_token" -e pcmGuardedQa true -e pcmGuardedOwnerToken "$owner_token" -e class cz.garon.pulselane.PcmOutputAdapterInstrumentedTest#preparedOutputMatrixPreservesFramesClockSeekAndEof,cz.garon.pulselane.PcmAudioTrackGuardedInstrumentedTest#independentPreEofEventRemainsMappableAfterCompletion) ;;
    pcm-output-high-rate) test_args=(-e silentAudioTests true -e pcmOutputQa true -e pcmOutputOwnerToken "$owner_token" -e pcmOutputDiagnosticCase manual_s32_explicit_java_5point1_192000 -e class cz.garon.pulselane.PcmOutputAdapterInstrumentedTest#preparedOutputMatrixPreservesFramesClockSeekAndEof) ;;
    pcm-fractional) test_args=(-e pcm48kQa true -e pcm48kOwnerToken "$owner_token" -e class cz.garon.pulselane.Pcm48kCacheInstrumentedTest) ;;
    pcm-formats) test_args=(-e pcmFormatsQa true -e pcmFormatsOwnerToken "$owner_token" -e class cz.garon.pulselane.PcmFormatsInstrumentedTest) ;;
    pcm-player) test_args=(-e silentAudioTests true -e pcmPlayerQa true -e pcmPlayerOwnerToken "$owner_token" -e class cz.garon.pulselane.PcmAudioTrackPlayerInstrumentedTest) ;;
    pcm-game-pause) test_args=(-e silentAudioTests true -e gamePcmPauseBoundaryQa true -e gamePcmPauseBoundaryOwnerToken "$owner_token" -e class cz.garon.pulselane.GamePcmPauseBoundaryInstrumentedTest) ;;
    pcm-app-compatibility) test_args=(-e silentAudioTests true -e gamePcmPauseBoundaryQa true -e gamePcmPauseBoundaryOwnerToken "$owner_token" -e gamePcmEndFlowQa true -e gamePcmEndFlowOwnerToken "$owner_token" -e gamePcmCompatibilityQa true -e gamePcmCompatibilityOwnerToken "$owner_token" -e lifecycleQa true -e lifecycleOwnerToken "$owner_token" -e class cz.garon.pulselane.GamePcmPauseBoundaryInstrumentedTest,cz.garon.pulselane.GamePcmEndFlowInstrumentedTest,cz.garon.pulselane.GamePcmCompatibilityInstrumentedTest,cz.garon.pulselane.GameWindowFocusInstrumentedTest) ;;
    pcm-game-end) test_args=(-e silentAudioTests true -e gamePcmEndFlowQa true -e gamePcmEndFlowOwnerToken "$owner_token" -e class cz.garon.pulselane.GamePcmEndFlowInstrumentedTest) ;;
    pcm-game-silent-end) test_args=(-e silentAudioTests true -e gamePcmEndFlowQa true -e gamePcmEndFlowOwnerToken "$owner_token" -e class cz.garon.pulselane.GamePcmEndFlowInstrumentedTest#calibratedLastNoteAfterReplayPublishesCompletedRecord) ;;
    pcm-silent) test_args=(-e silentAudioTests true -e pcmSilentQa true -e pcmSilentOwnerToken "$owner_token" -e class cz.garon.pulselane.PcmSilentPostrollInstrumentedTest) ;;
    pcm-guarded) test_args=(-e silentAudioTests true -e pcmGuardedQa true -e pcmGuardedOwnerToken "$owner_token" -e class cz.garon.pulselane.PcmAudioTrackGuardedInstrumentedTest) ;;
    pcm-startup) test_args=(-e silentAudioTests true -e pcmStartupQa true -e pcmStartupOwnerToken "$owner_token" -e class cz.garon.pulselane.PcmAudioTrackStartupInstrumentedTest) ;;
    lifecycle) test_args=(-e silentAudioTests true -e lifecycleQa true -e lifecycleOwnerToken "$owner_token" -e class cz.garon.pulselane.GameWindowFocusInstrumentedTest) ;;
    ui)
        python3 scripts/export-calibration-evidence.py backup-font --token "$owner_token" --suite ui
        test_args=(-e silentAudioTests true -e uiQa true -e uiQaOwnerToken "$owner_token" -e class cz.garon.pulselane.UiScreenshotsInstrumentedTest)
        ;;
esac
instrumentation_started=1
instrumentation_timeout=300
[ "$suite" != pcm-app-compatibility ] || instrumentation_timeout=600
[ "$suite" != frames ] || instrumentation_timeout=120
[ "$suite" != pause ] || instrumentation_timeout=90
[ "$suite" != pause-seek ] || instrumentation_timeout=90
[ "$suite" != pcm-cache ] || instrumentation_timeout=90
[ "$suite" != pcm-compatibility ] || instrumentation_timeout=90
[ "$suite" != pcm-output ] || instrumentation_timeout=120
[ "$suite" != pcm-output-high-rate ] || instrumentation_timeout=90
[ "$suite" != pcm-fractional ] || instrumentation_timeout=60
[ "$suite" != pcm-formats ] || instrumentation_timeout=60
[ "$suite" != pcm-player ] || instrumentation_timeout=90
[ "$suite" != pcm-guarded ] || instrumentation_timeout=120
[ "$suite" != pcm-silent ] || instrumentation_timeout=90
[ "$suite" != pcm-game-pause ] || instrumentation_timeout=90
[ "$suite" != pcm-game-end ] || instrumentation_timeout=120
[ "$suite" != pcm-game-silent-end ] || instrumentation_timeout=90
[ "$suite" != pcm-startup ] || instrumentation_timeout=90
python3 -c 'import subprocess, sys; subprocess.run(sys.argv[2:], timeout=int(sys.argv[1]), check=True)' "$instrumentation_timeout" \
    adb -s "$serial" shell am instrument -w -r \
    "${test_args[@]}" \
    cz.garon.pulselane.test/androidx.test.runner.AndroidJUnitRunner \
    | tee "$instrumentation_log" ".local/logs/$suite-instrumentation.txt"
python3 - "$instrumentation_log" "$suite" <<'PY'
from pathlib import Path
import re
import sys
report = Path(sys.argv[1]).read_text()
suite = sys.argv[2]
if suite == 'pcm-app-compatibility':
    sys.path.insert(0, str(Path('scripts').resolve()))
    from pcm_app_batch_evidence import native_methods_pass
    assert native_methods_pass(report), 'Expected six exact successful PCM application methods, no skips'
    print('Six PCM application methods completed; six owned reports are checked during export.')
    sys.exit(0)
assert re.search(r'^OK \([1-9][0-9]* tests?\)', report, re.M), f'{suite} instrumentation did not finish successfully'
assert not re.search(r'^INSTRUMENTATION_STATUS_CODE: -[1-9]', report, re.M), f'Failed or skipped tests are not a verified {suite} pass'
classes = {'gameplay': ('GameAudioPlayerTest', 'GameFlowInstrumentedTest', 'ScoreStoreInstrumentedTest', 'GameCalibrationInstrumentedTest'),
           'imports': ('ImportInstrumentedTest',),
           'records': ('ScoreStoreInstrumentedTest', 'ScoreStorePublicationInstrumentedTest'),
           'maps': ('MapHistoryInstrumentedTest',),
           'map-ui': ('MapHistoryUiInstrumentedTest',),
           'frames': ('GameFrameMetricsInstrumentedTest',),
           'pause': ('GamePauseBoundaryInstrumentedTest',),
           'pause-seek': ('GamePauseSeekInstrumentedTest',),
           'pcm-cache': ('PcmAudioFileInstrumentedTest',),
           'pcm-compatibility': ('PlayablePcmDecoderInstrumentedTest',),
           'pcm-output': ('PcmOutputAdapterInstrumentedTest', 'PcmAudioTrackGuardedInstrumentedTest'),
           'pcm-output-high-rate': ('PcmOutputAdapterInstrumentedTest',),
           'pcm-fractional': ('Pcm48kCacheInstrumentedTest',),
           'pcm-formats': ('PcmFormatsInstrumentedTest',),
           'pcm-player': ('PcmAudioTrackPlayerInstrumentedTest',),
           'pcm-guarded': ('PcmAudioTrackGuardedInstrumentedTest',),
           'pcm-silent': ('PcmSilentPostrollInstrumentedTest',),
           'pcm-game-pause': ('GamePcmPauseBoundaryInstrumentedTest',),
           'pcm-game-end': ('GamePcmEndFlowInstrumentedTest',),
           'pcm-game-silent-end': ('GamePcmEndFlowInstrumentedTest',),
           'pcm-startup': ('PcmAudioTrackStartupInstrumentedTest',),
           'lifecycle': ('GameWindowFocusInstrumentedTest',),
           'ui': ('UiScreenshotsInstrumentedTest',)}[suite]
for name in classes:
    assert f'INSTRUMENTATION_STATUS: class=cz.garon.pulselane.{name}' in report, f'Missing suite: {name}'
if suite == 'gameplay':
    print('Native audio, game flow, pointer routing, persistent records and application calibration passed in the silent AVD.')
else:
    expected = {'imports': 8, 'records': 4, 'maps': 6, 'map-ui': 1, 'frames': 1, 'pause': 1, 'pause-seek': 4, 'pcm-cache': 1, 'pcm-compatibility': 1, 'pcm-output': 2, 'pcm-output-high-rate': 1, 'pcm-fractional': 1, 'pcm-formats': 1, 'pcm-player': 1, 'pcm-guarded': 3, 'pcm-silent': 1, 'pcm-game-pause': 1, 'pcm-game-end': 2, 'pcm-game-silent-end': 1, 'pcm-startup': 1, 'lifecycle': 1, 'ui': 1}[suite]
    assert re.search(rf'^OK \({expected} tests?\)', report, re.M), f'Expected exactly {expected} {suite} tests'
    print(f'{suite} instrumentation completed; evidence completeness is checked during export.')
PY
