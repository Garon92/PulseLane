#!/usr/bin/env bash
# Local-only real music import. Audio is staged privately, never added to either APK.
set -euo pipefail
skip_build=0
compact=0
boot_timeout=180
boot_timeout_set=0
logs=.local/logs
logs_set=0
pcm_dir=
fresh_library=0
limit=900
while [ "$#" -gt 0 ]; do
    case "$1" in
        --skip-build) [ "$skip_build" = 0 ] || { echo 'Duplicate --skip-build' >&2; exit 2; }; skip_build=1; shift ;;
        --compact) [ "$compact" = 0 ] || { echo 'Duplicate --compact' >&2; exit 2; }; compact=1; shift ;;
        --boot-timeout)
            [ "$#" -ge 2 ] && [ "$boot_timeout_set" = 0 ] || { echo 'Missing or duplicate boot timeout' >&2; exit 2; }
            [[ "$2" =~ ^[1-6][0-9]{2}$ ]] && [ "$2" -ge 180 ] && [ "$2" -le 600 ] || {
                echo 'Boot timeout must be an integer from 180 to 600 seconds.' >&2; exit 2
            }
            boot_timeout="$2"; boot_timeout_set=1; shift 2 ;;
        --logs|--pcm)
            [ "$#" -ge 2 ] && [[ "$2" =~ ^\.local/[A-Za-z0-9._/-]+$ ]] && [[ "$2" != *..* ]] || {
                echo "$1 needs a directory under .local/" >&2; exit 2
            }
            if [ "$1" = --logs ]; then [ "$logs_set" = 0 ] || { echo 'Duplicate --logs' >&2; exit 2; }; logs="$2"; logs_set=1
            else [ -z "$pcm_dir" ] || { echo 'Duplicate --pcm' >&2; exit 2; }; pcm_dir="$2"; fi
            shift 2 ;;
        --limit)
            [ "$#" -ge 2 ] && [[ "$2" =~ ^[1-9][0-9]{2,3}$ ]] && [ "$2" -ge 900 ] && [ "$2" -le 5400 ] || {
                echo 'The import limit must be 900 to 5400 seconds.' >&2; exit 2
            }
            limit="$2"; shift 2 ;;
        --fresh-library) [ "$fresh_library" = 0 ] || { echo 'Duplicate --fresh-library' >&2; exit 2; }; fresh_library=1; shift ;;
        --help|-h)
            echo 'Usage: scripts/verify-corpus.sh [--skip-build] [--compact] [--boot-timeout 180..600] [--logs .local/<dir>]'
            echo '       [--pcm .local/<dir>] [--fresh-library] [--limit 900..5400]'
            echo '  --logs           where reports and logs go (default .local/logs)'
            echo '  --pcm            also export each song'"'"'s Android canonical PCM (<id>.f32) with its charts to this directory'
            echo '  --fresh-library  clear the app data in the AVD first, so every corpus song is imported anew'
            echo '  --limit          seconds for the whole import (default 900; a busy host needs several times more)'
            exit 0 ;;
        *) echo "Unknown option: $1. Use --help for supported options." >&2; exit 2 ;;
    esac
done
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
mkdir -p "$logs"
if [ -n "$pcm_dir" ] && [ -e "$pcm_dir" ] && [ -n "$(ls -A "$pcm_dir")" ]; then
    echo "$pcm_dir is not empty; PCM from two runs must not mix." >&2
    exit 2
fi
serial=emulator-5580
package=cz.garon.pulselane
emulator_ready=0
results_exported=0
owner_token="$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
metadata_export_dir="$logs/corpus-song-data-$owner_token"
bounded() {
    python3 -c 'import subprocess, sys; subprocess.run(sys.argv[2:], timeout=int(sys.argv[1]), check=True)' "$@"
}
cleanup() {
    local result=$?
    trap - EXIT
    # A refused start must not remove staging or stop another run's AVD.
    if bash scripts/emulator.sh owned --owner-token "$owner_token"; then
        if [ "$result" -ne 0 ]; then
            bounded 15 adb -s "$serial" logcat -d -t 1500 > $logs/corpus-failure-logcat.txt 2>&1 || true
        fi
        if [ "$emulator_ready" = 1 ]; then
            if ! bounded 15 adb -s "$serial" shell run-as "$package" rm -rf files/local-corpus; then
                echo 'Could not remove private corpus staging; the imported library is retained.' >&2
                [ "$result" -ne 0 ] || result=1
            fi
            # Keep the sole remaining metadata evidence if export was interrupted.
            if [ "$results_exported" = 1 ] && ! bounded 15 adb -s "$serial" shell run-as "$package" rm -rf files/local-corpus-results; then
                echo 'Could not remove exported private corpus metadata.' >&2
                [ "$result" -ne 0 ] || result=1
            fi
        fi
    fi
    if ! bash scripts/emulator.sh stop --owner-token "$owner_token"; then
        echo 'Owned emulator cleanup/restoration failed; retained owner record and backups need review.' >&2
        [ "$result" -ne 0 ] || result=1
    fi
    exit "$result"
}

# Validate every source before starting a build or emulator; paths stay inside the corpus.
python3 - <<'PY'
import hashlib
import json
import re
from pathlib import Path

root = Path('test-data/audio').resolve()
manifest = json.loads((root / 'manifest.json').read_text())
tracks = manifest['tracks']
assert tracks, 'Empty local corpus'
assert len({track['id'] for track in tracks}) == len(tracks), 'Duplicate corpus IDs'
for track in tracks:
    assert re.fullmatch(r'[a-z0-9-]+', track['id']), 'Invalid corpus ID'
    filename = track['filename']
    source = root / filename
    assert Path(filename).name == filename and source.resolve().parent == root, 'Invalid corpus path'
    assert source.is_file() and 0 < source.stat().st_size <= 100 * 1024 * 1024, filename
    assert 0 < float(track['duration_seconds']) <= 600, filename
    assert isinstance(track['artists'], list) and track['title'], filename
    with source.open('rb') as audio:
        assert hashlib.file_digest(audio, 'sha256').hexdigest() == track['sha256'], filename
print(f'Validated {len(tracks)} local source files.', flush=True)
PY

if [ "$skip_build" = 0 ]; then
    nice -n 10 ./gradlew --max-workers=2 :app:assembleDebug :app:assembleDebugAndroidTest
elif [ ! -s app/build/outputs/apk/debug/app-debug.apk ] || [ ! -s app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk ]; then
    echo '--skip-build requires existing debug and instrumentation APKs.' >&2
    exit 1
fi
test -s app/build/outputs/apk/debug/app-debug.apk
test -s app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP
start_args=(start --require-new --owner-token "$owner_token" --boot-timeout "$boot_timeout")
[ "$compact" = 0 ] || start_args+=(--compact)
bash scripts/emulator.sh "${start_args[@]}"
emulator_ready=1
bounded 60 adb -s "$serial" install -r app/build/outputs/apk/debug/app-debug.apk
bounded 60 adb -s "$serial" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# Songs saved by an older mapper would be regenerated by a reimport, which the reuse checks refuse.
[ "$fresh_library" = 0 ] || bounded 30 adb -s "$serial" shell pm clear "$package"
bounded 15 adb -s "$serial" shell run-as "$package" mkdir -p files/local-corpus
bounded 15 adb -s "$serial" shell run-as "$package" rm -f files/local-corpus-report.json
bounded 15 adb -s "$serial" shell run-as "$package" rm -rf files/local-corpus-results

CORPUS_LOGS="$logs" python3 - <<'PY'
import json
import os
import subprocess
from pathlib import Path

root = Path('test-data/audio')
manifest = json.loads((root / 'manifest.json').read_text())
base = ['adb', '-s', 'emulator-5580', 'exec-in', 'run-as', 'cz.garon.pulselane', 'dd', 'bs=65536']
def stage(stream, name):
    completed = subprocess.run(base + ['of=files/local-corpus/' + name], stdin=stream,
                               stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=120)
    if completed.returncode:
        raise RuntimeError(completed.stderr.decode(errors='replace'))
for index, track in enumerate(manifest['tracks']):
    track['device_filename'] = f'{index:03d}.mp3'
    with (root / track['filename']).open('rb') as source:
        stage(source, track['device_filename'])
# subprocess needs a real file descriptor for stdin; keep the transformed manifest local.
staged_manifest = Path(os.environ['CORPUS_LOGS']) / 'corpus-device-manifest.json'
staged_manifest.write_text(json.dumps(manifest, ensure_ascii=False))
with staged_manifest.open('rb') as source:
    stage(source, 'manifest.json')
print(f'Staged {len(manifest["tracks"])} files in the app private directory.', flush=True)
PY

run_failed=0
rm -f $logs/corpus-report.json $logs/corpus-song-data.tar
bounded 20 adb -s "$serial" shell dumpsys dropbox --print data_app_crash \
    > $logs/corpus-previous-crashes.txt 2>&1 || true
bounded 20 adb -s "$serial" shell dumpsys dropbox --print data_app_native_crash \
    > $logs/corpus-previous-native-crashes.txt 2>&1 || true
instrument_args=(-e class cz.garon.pulselane.LocalCorpusInstrumentedTest -e localCorpus true)
[ -z "$pcm_dir" ] || instrument_args+=(-e corpusPcm true)
if ! bounded "$limit" adb -s "$serial" shell am instrument -w -r "${instrument_args[@]}" \
    cz.garon.pulselane.test/androidx.test.runner.AndroidJUnitRunner \
    | tee $logs/corpus-instrumentation.txt; then
    run_failed=1
fi
if ! bash scripts/emulator.sh owned --owner-token "$owner_token"; then
    echo 'Emulator ownership changed; refusing further device commands.' >&2
    exit 1
fi
if [ "$run_failed" != 0 ]; then
    # Killing a timed-out adb client does not necessarily stop the guest test.
    # Quiesce only our target app before exporting its possibly partial evidence.
    bounded 15 adb -s "$serial" shell am force-stop "$package"
fi
# Capture diagnostics before any export or cleanup can fail or stop the AVD.
bounded 15 adb -s "$serial" logcat -d -b crash -v threadtime > $logs/corpus-crash-logcat.txt 2>&1 || true
bounded 15 adb -s "$serial" logcat -d -b main -b system -v threadtime '*:W' 'TestRunner:V' 'AndroidJUnitRunner:V' \
    > $logs/corpus-logcat.txt 2>&1 || true

if bounded 15 adb -s "$serial" shell run-as "$package" test -f files/local-corpus-report.json; then
    if bounded 30 adb -s "$serial" exec-out run-as "$package" cat files/local-corpus-report.json > $logs/corpus-report.json.tmp && \
       python3 -c 'import json, sys; json.load(open(sys.argv[1]))' "$logs/corpus-report.json.tmp"; then
        mv $logs/corpus-report.json.tmp $logs/corpus-report.json
    else
        echo 'Could not export a valid device report; inspect corpus-report.json.tmp and crash logs.' >&2
        run_failed=1
    fi
else
    echo 'No corpus report was created; inspect corpus-crash-logcat.txt and corpus-logcat.txt.' >&2
    run_failed=1
fi

if [ -f $logs/corpus-report.json ]; then
    if bounded 15 adb -s "$serial" shell run-as "$package" test -d files/local-corpus-results && \
       bounded 300 adb -s "$serial" exec-out run-as "$package" tar -cf - -C files/local-corpus-results . > $logs/corpus-song-data.tar.tmp && \
       bounded 60 tar -tf $logs/corpus-song-data.tar.tmp >/dev/null 2>&1; then
        mv $logs/corpus-song-data.tar.tmp $logs/corpus-song-data.tar
        # A fresh directory prevents old JSON from filling gaps in a partial run.
        mkdir "$metadata_export_dir"
        bounded 120 tar -xf $logs/corpus-song-data.tar -C "$metadata_export_dir"
        results_exported=1
        echo "Song metadata exported to $metadata_export_dir"
        if [ -n "$pcm_dir" ]; then
            # PCM with the charts ART made from it and the report that holds their hashes (lab android).
            mkdir -p "$pcm_dir"
            mv "$metadata_export_dir"/*.f32 "$pcm_dir"/
            cp "$metadata_export_dir"/*.current.json $logs/corpus-report.json "$pcm_dir"/
            rm $logs/corpus-song-data.tar
            echo "Android canonical PCM exported to $pcm_dir"
        fi
    else
        echo 'Could not export song metadata; inspect corpus-song-data.tar.tmp and crash logs.' >&2
        run_failed=1
    fi
fi
if [ "$run_failed" != 0 ] || ! grep -Eq '^OK \(1 test\)' $logs/corpus-instrumentation.txt; then
    echo "Corpus validation failed; inspect $logs/corpus-instrumentation.txt, corpus-crash-logcat.txt and corpus-logcat.txt." >&2
    exit 1
fi
CORPUS_LOGS="$logs" python3 - <<'PY'
import json
import os
from pathlib import Path
report = json.loads((Path(os.environ['CORPUS_LOGS']) / 'corpus-report.json').read_text())
assert report['status'] == 'passed'
assert report['passed_tracks'] == report['expected_tracks']
print(f'Validated {report["passed_tracks"]} songs and {report["passed_tracks"] * 4} persisted charts; the library stays installed in the silent AVD.')
PY
