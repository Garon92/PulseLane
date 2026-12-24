#!/usr/bin/env bash
# Diagnostics only: PCM is generated in memory, never played or saved as audio.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"

suite="development"
output=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        --suite)
            [ "$#" -ge 2 ] || { echo 'Missing --suite value' >&2; exit 2; }
            suite="$2"; shift 2 ;;
        --help|-h)
            echo 'Usage: bash scripts/dynamics-benchmark.sh [OUTPUT.json] [--suite development|validation|all]'
            echo 'Default: development only. Existing files and .local/baselines are never overwritten.'
            exit 0 ;;
        --*) echo "Unknown option: $1" >&2; exit 2 ;;
        *) [ -z "$output" ] || { echo 'Only one output path is allowed' >&2; exit 2; }
           output="$1"; shift ;;
    esac
done
case "$suite" in development|validation|all) ;; *) echo "Invalid suite: $suite" >&2; exit 2 ;; esac
output="${output:-.local/logs/dynamics-${suite}-$(date -u +%Y%m%dT%H%M%SZ).json}"
python3 - "$output" <<'PY'
from pathlib import Path
import sys
target = Path(sys.argv[1]).resolve()
baseline = Path('.local/baselines').resolve()
if target == baseline or baseline in target.parents:
    raise SystemExit('Refusing to write inside preserved .local/baselines')
if target.exists():
    raise SystemExit(f'Refusing to overwrite {target}')
PY

java_version="$(java -version 2>&1)"
case "$java_version" in *'version "21.'*|*'version "21"'*) ;; *) echo 'Pinned JDK 21 is required; check scripts/env.sh / PULSE_JAVA_HOME' >&2; exit 2 ;; esac
stdlib="$(python3 - <<'PY'
from pathlib import Path
paths = list(Path('.local/gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/2.2.10').glob('*/kotlin-stdlib-2.2.10.jar'))
assert len(paths) == 1, 'Build :core:classes first with the pinned wrapper to populate Kotlin 2.2.10'
print(paths[0])
PY
)"
test -f core/build/classes/kotlin/main/cz/garon/pulselane/core/AudioAnalyzer.class || {
    echo 'Build :core:classes first; this benchmark never rebuilds production code.' >&2; exit 2;
}
mkdir -p .local/dynamics-benchmark-classes .local/logs
provenance="$(mktemp .local/logs/dynamics-provenance.XXXXXX)"
trap 'rm -f "$provenance"' EXIT
python3 - "$provenance" "$stdlib" "$java_version" <<'PY'
import hashlib, json, sys
from pathlib import Path
def digest(path): return hashlib.sha256(path.read_bytes()).hexdigest()
paths = sorted(Path('core/src/main/kotlin').rglob('*.kt')) + sorted(Path('core/build/classes/kotlin/main').rglob('*.class'))
paths += [Path('scripts/DynamicsBenchmark.java'), Path('scripts/dynamics-benchmark.sh'), Path(sys.argv[2])]
metadata = {'java_version': sys.argv[3], 'stdlib_path': sys.argv[2],
            'source_and_compiled_sha256': {str(p): digest(p) for p in paths}}
Path(sys.argv[1]).write_text(json.dumps(metadata))
PY
classpath="core/build/classes/kotlin/main:$stdlib"
nice -n 10 javac -J-Xmx128m -J-XX:ActiveProcessorCount=1 --release 17 -cp "$classpath" \
    -d .local/dynamics-benchmark-classes scripts/DynamicsBenchmark.java
nice -n 10 java -Xmx512m -XX:ActiveProcessorCount=1 -cp ".local/dynamics-benchmark-classes:$classpath" \
    DynamicsBenchmark "$output" "$suite"
python3 - "$output" "$provenance" <<'PY'
import hashlib, json, sys
from pathlib import Path
target = Path(sys.argv[1])
metadata = json.loads(Path(sys.argv[2]).read_text())
expected = metadata['source_and_compiled_sha256']
current = {str(p) for p in Path('core/src/main/kotlin').rglob('*.kt')}
current |= {str(p) for p in Path('core/build/classes/kotlin/main').rglob('*.class')}
current |= {'scripts/DynamicsBenchmark.java', 'scripts/dynamics-benchmark.sh', metadata['stdlib_path']}
changed = sorted(set(expected) ^ current)
changed += [name for name in sorted(set(expected) & current)
            if not Path(name).is_file() or hashlib.sha256(Path(name).read_bytes()).hexdigest() != expected[name]]
report = json.loads(target.read_text())
report['provenance'] = metadata
report['provenance']['inputs_unchanged_during_run'] = not changed
report['provenance']['changed_inputs'] = changed
report['provenance']['compiled_matches_source_asserted'] = False
target.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
if changed:
    raise SystemExit('Source/classes changed during the run; report is marked invalid: ' + ', '.join(changed))
PY
