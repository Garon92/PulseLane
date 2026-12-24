#!/usr/bin/env bash
# Task 9.3: the checks of a release in one go, quickest first, stopping at the first failure.
set -uo pipefail
usage() {
    cat <<'EOF'
Usage: scripts/release-check.sh --letter X --run RUN --previous RUN [--pcm DIR] [--host-only]

  1. Core and lab tests, the app and its tests compile, release lint: a lint error stops the release here, not after
     the emulator gate. Then a notice whether the bundled YouTube downloader is still current (scripts/check-youtube.sh).
  2. The corpus charts of the working tree (lab android RUN over the newest Android PCM, or --pcm DIR), their difference
     from the previous release's run, metrics, the owner's checks, the generator trace, Hard = Extreme stretches, holes
     and the synthetic suite, into .local/lab/release-X/. With the previous release's analysis and mapper version the
     synthetic table must equal that release's.
  3. Unless --host-only: the emulator gate. scripts/verify-corpus.sh imports the corpus into a fresh library and exports
     its PCM to .local/lab/corpus-pcm-X; the charts from that PCM must equal the release run (JVM = ART); then
     scripts/android-tests.sh --retry release.
  4. Unless --host-only: scripts/package-private.sh, the APK copied to PulseLane-<version>.apk, its certificate compared
     with the newest older PulseLane-*.apk.

Left by hand: the version bump before this, the independent re-measurement and the changelog entry, committed on main.
Then always scripts/publish.sh: a release is not finished until its APK is on GitHub (AGENTS.md).
EOF
}
letter=""; run=""; previous=""; pcm=""; host_only=0
while [ "$#" -gt 0 ]; do
    case "$1" in
        --letter) [ "$#" -ge 2 ] || { usage >&2; exit 2; }; letter="$2"; shift 2 ;;
        --run) [ "$#" -ge 2 ] || { usage >&2; exit 2; }; run="$2"; shift 2 ;;
        --previous) [ "$#" -ge 2 ] || { usage >&2; exit 2; }; previous="$2"; shift 2 ;;
        --pcm) [ "$#" -ge 2 ] || { usage >&2; exit 2; }; pcm="$2"; shift 2 ;;
        --host-only) host_only=1; shift ;;
        --help|-h) usage; exit 0 ;;
        *) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
    esac
done
[[ "$letter" =~ ^[a-z0-9-]+$ ]] && [[ "$run" =~ ^[A-Za-z0-9.-]+$ ]] && [[ "$previous" =~ ^[A-Za-z0-9.-]+$ ]] || { usage >&2; exit 2; }
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
[ -f ".local/lab/runs/$previous/run.txt" ] || { echo "No lab run $previous" >&2; exit 2; }
[ -n "$pcm" ] || pcm="$(ls -td .local/lab/corpus-pcm-* 2>/dev/null | head -1)"
[ -f "$pcm/corpus-report.json" ] || { echo "No Android PCM corpus in ${pcm:-.local/lab/corpus-pcm-*}" >&2; exit 2; }
out=".local/lab/release-$letter"
mkdir -p "$out"
summary="$out/summary.txt"
note() { echo "$(date +%H:%M) $*" | tee -a "$summary"; }
stop() { note "stopped: $*"; exit 1; }
version="$(sed -n 's/^ *versionName = "\(.*\)"/\1/p' app/build.gradle.kts | head -1)"
note "release $letter, version $version, commit $(git rev-parse --short HEAD)$(git diff --quiet HEAD -- app core lab 2>/dev/null || echo +), run $run against $previous, PCM $pcm"

# 1. Tests, compilation and release lint.
nice -n 10 ./gradlew --no-daemon --max-workers=2 -q --continue :core:test :lab:test :app:compileDebugKotlin \
    :app:compileDebugAndroidTestKotlin :app:lintRelease > "$out/tests.txt" 2>&1
tests=$?
python3 -I - >> "$summary" <<'PY'
import glob, xml.etree.ElementTree as ET
for module in ("core", "lab"):
    total = failed = 0
    for path in glob.glob(f"{module}/build/test-results/test/*.xml"):
        root = ET.parse(path).getroot()
        total += int(root.get("tests")); failed += int(root.get("failures")) + int(root.get("errors"))
    print(f"      {module} tests {total}, failed {failed}")
PY
grep -E "^Lint found|Lint found [0-9]+ errors" "$out/tests.txt" | head -2 | sed 's/^/      /' >> "$summary"
[ "$tests" = 0 ] || stop "tests, compilation or release lint failed (see $out/tests.txt)"
# The emulator gate trusts this reader to call a crashed or empty test run a failure.
python3 -I scripts/android-test-results.py --self-test >> "$out/tests.txt" 2>&1 || stop "the reader of the emulator's test logs fails its own check (see $out/tests.txt)"
note "tests, compilation and release lint passed"
# The bundled YouTube downloader ages without any change here. A notice only: a release does not wait for YouTube.
note "YouTube import: $(bash scripts/check-youtube.sh 2>&1 | tail -1 | cut -c1-200)"

# 2. The corpus charts against the previous release.
nice -n 10 bash scripts/lab.sh android "$run" --pcm "$pcm" --replace > "$out/android.txt" 2>&1 || stop "lab android failed"
bash scripts/lab.sh metrics "$run" > "$out/metrics.txt" 2>&1 || stop "lab metrics failed"
bash scripts/lab.sh diff "$previous" "$run" > "$out/diff.txt" 2>&1
grep -E "^(easy|normal|hard|extreme) " "$out/diff.txt" | sed 's/^/      /' >> "$summary"
grep -E "^(nested share|identical >=8 s share|rho_intensity median|rho_events median|gap_audible_s sum)" "$out/diff.txt" | sed 's/^/      /' >> "$summary"
bash scripts/lab.sh checks "$run" > "$out/checks.txt" 2>&1
checks=$?
grep -E "checks (passed|failed)|^FAIL" "$out/checks.txt" | sed 's/^/      /' >> "$summary"
[ "$checks" = 0 ] || stop "an owner's check failed (see $out/checks.txt)"
nice -n 10 bash scripts/lab.sh trace "$run" > "$out/trace.txt" 2>&1 || stop "the generator trace differs from the saved charts"
bash scripts/lab.sh identical "$run" > "$out/identical.txt" 2>&1 && head -1 "$out/identical.txt" | sed 's/^/      /' >> "$summary"
bash scripts/lab.sh holes "$run" > "$out/holes.txt" 2>&1 && sed -n 2,6p "$out/holes.txt" | sed 's/^/      /' >> "$summary"
nice -n 10 bash scripts/lab.sh synth "$run-synth" --replace > "$out/synth.txt" 2>&1 || stop "the synthetic suite failed"
tail -2 "$out/synth.txt" | sed 's/^/      /' >> "$summary"
# lab synth only prints its table. With the analysis and the mapper of the previous release it has to be that release's
# table to the byte: anything else moved the analysis without a new version. With a new version the changed rows are
# counted here and judged by hand as before.
old_synth=".local/lab/runs/$previous-synth"; new_synth=".local/lab/runs/$run-synth"
if [ -f "$old_synth/synth.tsv" ] && [ -f "$old_synth/run.txt" ]; then
    synth_versions() { grep -E '^(algorithm|analysis)=' "$1/run.txt" | sort | tr '\n' ' '; }
    changed="$(diff "$old_synth/synth.tsv" "$new_synth/synth.tsv" | grep -c '^>')"
    if [ "$(synth_versions "$old_synth")" = "$(synth_versions "$new_synth")" ]; then
        cmp -s "$old_synth/synth.tsv" "$new_synth/synth.tsv" ||
            stop "the synthetic table differs from $previous-synth ($changed changed rows) with the same analysis and mapper version: compare $new_synth/synth.tsv"
        note "synthetic table equal to $previous-synth"
    else
        note "synthetic table: new analysis or mapper version, $changed row(s) differ from $previous-synth"
    fi
else
    note "no synthetic table of $previous to compare with"
fi
note "corpus charts measured"
[ "$host_only" = 0 ] || { note "host only: the emulator gate and the package are left out"; exit 0; }

# 3. The emulator gate. The build and the emulator lower their own priority; a second "nice" here starved the emulator.
bash scripts/verify-corpus.sh --compact --logs ".local/lab/corpus-android-$letter" --pcm ".local/lab/corpus-pcm-$letter" \
    --fresh-library > "$out/verify-corpus.txt" 2>&1 || stop "the corpus import on the emulator failed (see $out/verify-corpus.txt)"
tail -2 "$out/verify-corpus.txt" | sed 's/^/      /' >> "$summary"
bash scripts/lab.sh android "$run-art" --pcm ".local/lab/corpus-pcm-$letter" --replace > "$out/art.txt" 2>&1 || stop "lab android over the emulator's PCM failed"
grep jvm_equals ".local/lab/runs/$run-art/run.txt" | sed 's/^/      /' >> "$summary"
bash scripts/lab.sh diff "$run" "$run-art" > "$out/art-vs-run.txt" 2>&1 || stop "the emulator's PCM gives other charts than the release run"
bash scripts/android-tests.sh --skip-build --retry release > "$out/android-tests.txt" 2>&1
gate=$?
grep -E "failed in the last attempt|fail:|error:" "$out/android-tests.txt" | sed 's/^/      /' >> "$summary"
[ "$gate" = 0 ] || stop "the release suite failed twice for a test (see $out/android-tests.txt)"
note "emulator gate passed"

# 4. The signed package.
nice -n 10 bash scripts/package-private.sh > "$out/package.txt" 2>&1 || stop "packaging failed (see $out/package.txt)"
checkpoint="$(sed -n 's/^Private APK checkpoint: //p' "$out/package.txt" | tail -1)"
[ -f "$checkpoint/pulselane.apk" ] || stop "no APK in the checkpoint $checkpoint"
older="$(ls -t PulseLane-*.apk 2>/dev/null | grep -v "PulseLane-$version.apk" | head -1)"
[ ! -e "PulseLane-$version.apk" ] || stop "PulseLane-$version.apk exists already"
cp "$checkpoint/pulselane.apk" "PulseLane-$version.apk" && chmod 444 "PulseLane-$version.apk"
apksigner="$(ls -d "$ANDROID_HOME"/build-tools/*/apksigner | tail -1)"
digest() { "$apksigner" verify --print-certs "$1" 2>/dev/null | sed -n 's/.*certificate SHA-256 digest: //p' | head -1; }
new_cert="$(digest "PulseLane-$version.apk")"
[ -n "$older" ] && [ "$new_cert" != "$(digest "$older")" ] && stop "PulseLane-$version.apk is signed with another certificate than $older"
note "PulseLane-$version.apk, SHA-256 $(shasum -a 256 "PulseLane-$version.apk" | cut -c1-64), certificate as ${older:-no older APK}"
note "not released yet: commit the changelog entry on main and run scripts/publish.sh"
