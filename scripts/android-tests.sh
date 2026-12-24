#!/usr/bin/env bash
# Task 9.1: the one runner of the instrumentation suites, on the project's silent emulator only.
set -uo pipefail
usage() {
    cat <<'EOF'
Usage: scripts/android-tests.sh [--plan] [--skip-build] [--retry] [--max-load 4.5] [--boot-timeout 180] <suite | Class | Class#method | all>...

Runs instrumentation tests on the project's silent emulator (emulator-5580, started and stopped here with its own owner
token; never a connected phone) and appends one row per test to .local/lab/android-tests/results.tsv: time, commit, version,
suite, attempt, class, test, result (pass, fail, error, skipped), the suite's seconds and the host's 5-minute load.
Suites are listed in scripts/android-suites.txt ("release" is the release gate, "all"
every class). Logs go to .local/lab/android-tests/<time>-<commit>/.

  --plan         only print what would run, one suite per line
  --skip-build   use the debug and test APKs already built
  --retry        run every failed test once more on the same emulator (the first game after an install often fails)
  --max-load L   start only once the host's 5-minute load is below L (default 4.5; waits up to 90 minutes)
  --boot-timeout S  give the emulator's cold boot S seconds (180..600, default 180; under load it can take longer)
EOF
}
plan_only=0; skip_build=0; retry=0; max_load=4.5; boot_timeout=180; targets=()
while [ "$#" -gt 0 ]; do
    case "$1" in
        --plan) plan_only=1; shift ;;
        --skip-build) skip_build=1; shift ;;
        --retry) retry=1; shift ;;
        --max-load) [ "$#" -ge 2 ] && [[ "$2" =~ ^[0-9]+(\.[0-9]+)?$ ]] || { echo 'Missing or invalid --max-load' >&2; exit 2; }; max_load="$2"; shift 2 ;;
        --boot-timeout) [ "$#" -ge 2 ] && [[ "$2" =~ ^[0-9]+$ ]] && [ "$2" -ge 180 ] && [ "$2" -le 600 ] || { echo 'Missing or invalid --boot-timeout (180..600)' >&2; exit 2; }; boot_timeout="$2"; shift 2 ;;
        --help|-h) usage; exit 0 ;;
        -*) echo "Unknown option: $1" >&2; exit 2 ;;
        *) targets+=("$1"); shift ;;
    esac
done
[ "${#targets[@]}" -gt 0 ] || { usage >&2; exit 2; }
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
suites_file=scripts/android-suites.txt
# Every target as "suite<TAB>spec,spec,...": a suite expands its @references, a class or test runs on its own.
plan="$(python3 -I - "$suites_file" app/src/androidTest/java/cz/garon/pulselane "${targets[@]}" <<'PY'
import os, re, sys
suites_file, test_dir, targets = sys.argv[1], sys.argv[2], sys.argv[3:]
suites = {}
for line in open(suites_file, encoding="utf-8"):
    line = line.strip()
    if line and not line.startswith("#"):
        name, *items = line.split()
        suites[name] = items
suites["all"] = sorted(f[:-3] for f in os.listdir(test_dir) if f.endswith("InstrumentedTest.kt"))
def expand(name, seen=()):
    if name in seen: sys.exit(f"suite {name} refers to itself")
    out = []
    for item in suites[name]:
        if item.startswith("@"):
            ref = item[1:]
            if ref not in suites: sys.exit(f"unknown suite {ref} in {name}")
            out.append((ref, [s for _, specs in expand(ref, seen + (name,)) for s in specs]))
        else: out.append((name, [item]))
    merged = {}
    for suite, specs in out: merged.setdefault(suite, []).extend(specs)
    return list(merged.items())
for target in targets:
    if target in suites: groups = expand(target)
    elif re.fullmatch(r"[A-Za-z0-9]+(#[A-Za-z0-9_]+)?", target) and target.split("#")[0] in suites["all"]:
        groups = [(target.split("#")[0], [target])]
    else: sys.exit(f"unknown suite or test {target}")
    for suite, specs in groups:
        print(suite + "\t" + ",".join("cz.garon.pulselane." + s for s in specs))
PY
)" || exit 2
if [ "$plan_only" = 1 ]; then echo "$plan" | awk -F'\t' '{ n = split($2, c, ","); print $1 ": " n " class(es) or test(s)" }'; exit 0; fi
commit="$(git rev-parse --short HEAD)$(git diff --quiet HEAD -- app core 2>/dev/null || echo +)"
version="$(sed -n 's/^ *versionName = "\(.*\)"/\1/p' app/build.gradle.kts | head -1)"
run_dir=".local/lab/android-tests/$(date -u +%Y%m%dT%H%M%SZ)-$commit"
mkdir -p "$run_dir"
summary="$run_dir/summary.txt"
table=.local/lab/android-tests/results.tsv
[ -s "$table" ] || printf 'time\tcommit\tversion\tsuite\tattempt\tclass\ttest\tresult\tsuite_seconds\tload\n' > "$table"
note() { echo "$*" | tee -a "$summary"; }
note "commit $commit, version $version, suites: ${targets[*]}"
if [ "$skip_build" = 0 ]; then
    nice -n 10 ./gradlew --no-daemon --max-workers=2 -q :app:assembleDebug :app:assembleDebugAndroidTest > "$run_dir/build.txt" 2>&1 \
        || { note "build failed"; grep -E '^e: ' "$run_dir/build.txt" | head -5 | tee -a "$summary"; exit 1; }
fi
apk=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
[ -s "$apk" ] && [ -s "$test_apk" ] || { note "debug or test APK missing"; exit 1; }
load5() { uptime | sed 's/.*averages*: //' | tr ',' ' ' | awk '{print $2}'; }
for i in $(seq 1 90); do
    python3 -c "import sys; sys.exit(0 if float('$(load5)') < float('$max_load') else 1)" && break
    [ "$i" = 90 ] && { note "$(date +%H:%M) 5-minute load $(load5) stayed at or above $max_load for 90 minutes: not started"; exit 3; }
    sleep 60
done
note "$(date +%H:%M) start at 5-minute load $(load5)"
serial=emulator-5580
runner=cz.garon.pulselane.test/androidx.test.runner.AndroidJUnitRunner
token="$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
stop() { bash scripts/emulator.sh stop --owner-token "$token" > "$run_dir/emulator-stop.txt" 2>&1; note "emulator stopped"; }
trap stop EXIT
bash scripts/emulator.sh start --compact --boot-timeout "$boot_timeout" --owner-token "$token" > "$run_dir/emulator-start.txt" 2>&1 || { note "emulator start failed"; exit 1; }
for file in "$apk" "$test_apk"; do timeout 120 adb -s "$serial" install -r "$file" >> "$run_dir/install.txt" 2>&1; done
[ "$(grep -c Success "$run_dir/install.txt")" = 2 ] || { note "install failed"; exit 1; }
timeout 30 adb -s "$serial" shell pm clear cz.garon.pulselane > /dev/null 2>&1
# The first import after clearing data asks for the notification permission, and the prompt would take the focus.
timeout 20 adb -s "$serial" shell pm grant cz.garon.pulselane android.permission.POST_NOTIFICATIONS > /dev/null 2>&1
focus() { timeout 20 adb -s "$serial" shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus | sed 's/^ *//'; }
# A "not responding" dialog of System UI after a boot under load holds the focus for every test; it is answered "Wait".
wait_button() {
    timeout 30 adb -s "$serial" shell uiautomator dump /data/local/tmp/pulselane-ui.xml > /dev/null 2>&1
    timeout 20 adb -s "$serial" shell cat /data/local/tmp/pulselane-ui.xml 2>/dev/null | python3 -I -c '
import re, sys
for node in re.findall(r"<node [^>]*>", sys.stdin.read()):
    if "resource-id=\"android:id/aerr_wait\"" in node:
        m = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node)
        if m: x1, y1, x2, y2 = map(int, m.groups()); print((x1 + x2) // 2, (y1 + y2) // 2); break'
}
answer_dialogs() {
    for i in $(seq 1 12); do
        current="$(focus)"
        echo "$current" | grep -q "Not Responding" || break
        xy="$(wait_button)"
        [ -z "$xy" ] || { timeout 20 adb -s "$serial" shell input tap $xy; note "$(date +%H:%M) answered Wait: $current"; }
        sleep 10
    done
}
answer_dialogs
# After the boot and the install the guest's two CPUs stay fully busy for some seconds (measured 23. 11.: 100 % up to about
# 30 s, then 10-20 %). A first game in that stretch misses its 250 ms pause confirmation (P5) and similar checks, so the
# first test waits for two 2-second windows below 30 % busy, at most 90 s.
guest_busy() {
    timeout 10 adb -s "$serial" shell 'head -1 /proc/stat; sleep 2; head -1 /proc/stat' 2>/dev/null | tr -d '\r' | python3 -I -c '
import sys
rows = [list(map(int, line.split()[1:])) for line in sys.stdin.read().split("\n") if line.startswith("cpu ")]
d = [b - a for a, b in zip(*rows)] if len(rows) == 2 else []
total = sum(d)
print(round(100 * (total - d[3] - d[4]) / total) if total > 0 else 100)'
}
quiet=0; waited=$(date +%s)
for i in $(seq 1 45); do
    busy="$(guest_busy)"
    if [ "${busy:-100}" -lt 30 ]; then quiet=$((quiet + 1)); [ "$quiet" -ge 2 ] && break; else quiet=0; fi
done
note "$(date +%H:%M) guest CPU ${busy:-?} % busy after $(( $(date +%s) - waited )) s of settling"
# On a busy host the dialog often comes only while the guest settles, just after the first look.
answer_dialogs
focus | grep -q "Not Responding" && { note "$(date +%H:%M) $(focus): not started"; exit 1; }
args=(-e silentAudioTests true -e pauseSeekQa true -e pcmGuardedQa true -e pcmGuardedOwnerToken "$token" -e pcmClockRecoveryQa true
      -e pcmClockRecoveryOwnerToken "$token" -e pcmSilentQa true -e pcmSilentOwnerToken "$token" -e lifecycleQa true
      -e lifecycleOwnerToken "$token" -e shareGrantQa true -e shareGrantOwnerToken "$token" -e shareTasksOwnerToken "$token"
      -e encodedFormatsQa true -e encodedFormatsOwnerToken "$token" -e uiQa true -e uiQaOwnerToken "$token")
# Share tests refuse to start while a PulseLane task is in Recents: bring it forward, then remove its root task.
clear_tasks() {
    timeout 20 adb -s "$serial" shell am start -W -n cz.garon.pulselane/cz.garon.pulselane.MainActivity > /dev/null 2>&1
    sleep 2
    timeout 20 adb -s "$serial" shell am stack list 2>/dev/null | python3 -I -c '
import re, sys
root = None
for line in sys.stdin:
    m = re.search(r"RootTask id=(\d+)", line)
    if m: root = m.group(1)
    if "cz.garon.pulselane" in line and root: print(root)' | sort -u | while read -r id; do
        timeout 20 adb -s "$serial" shell am stack remove "$id" > /dev/null 2>&1
    done
}
# Every class starts from cleared app data and empty Recents: one long instrumentation over many classes leaves imports,
# tasks and stuck loading behind (a first run over all 90 classes at once failed 26 tests that pass on their own).
reset_app() {
    timeout 30 adb -s "$serial" shell pm clear cz.garon.pulselane > /dev/null 2>&1
    timeout 20 adb -s "$serial" shell pm grant cz.garon.pulselane android.permission.POST_NOTIFICATIONS > /dev/null 2>&1
    # UiScreenshots sets the guest's font scale and restores it; a killed run must not leave large text to the next class.
    timeout 20 adb -s "$serial" shell settings --user 0 delete system font_scale > /dev/null 2>&1
    clear_tasks
}
# Runs one class (or tests of one class) of a suite and appends its tests to the table; prints failures as Class#method,
# or the class alone when its run did not finish (the retry then runs the whole class).
run_class() {
    local suite=$1 attempt=$2 classes=$3
    local name="${classes%%,*}"; name="${name##*.}"; name="${name%%#*}"
    local log="$run_dir/$suite-$attempt-$name.log" start=$(date +%s)
    reset_app
    timeout 1800 adb -s "$serial" shell am instrument -w -r "${args[@]}" -e class "$classes" "$runner" > "$log" 2>&1
    # A run that crashed, did not finish or ran no test is a failure of the whole class, not "0 failed".
    python3 -I scripts/android-test-results.py "$log" "$table" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$commit" "$version" "$suite" "$attempt" \
        "$(( $(date +%s) - start ))" "$(load5)" "$summary" "$name"
}
# Runs a suite class by class; prints the failed tests as Class#method.
run_suite() {
    local suite=$1 attempt=$2 specs=$3 cls
    for cls in $(echo "$specs" | tr ',' '\n' | sed 's/#.*//' | awk '!seen[$0]++'); do
        run_class "$suite" "$attempt" "$(echo "$specs" | tr ',' '\n' | grep -E "^$cls(#|$)" | paste -sd, -)"
    done
}
failed_all=()
# The plan comes on descriptor 3: adb shell reads standard input and would swallow the rest of the plan.
while IFS=$'\t' read -r suite classes <&3; do
    [ -n "$suite" ] || continue
    failed="$(run_suite "$suite" 1 "$classes")"
    if [ -n "$failed" ] && [ "$retry" = 1 ]; then failed="$(run_suite "$suite" 2 "$(echo "$failed" | paste -sd, -)")"; fi
    [ -z "$failed" ] || failed_all+=($failed)
done 3<<< "$plan"
note "$(date +%H:%M) done: ${#failed_all[@]} test(s) failed in the last attempt"
[ "${#failed_all[@]}" = 0 ]
