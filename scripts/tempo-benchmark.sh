#!/usr/bin/env bash
# Known synthetic event times; outputs diagnostics without playing or saving audio.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
mkdir -p .local/tempo-benchmark-classes .local/logs
output="${1:-.local/logs/tempo-benchmark.json}"
stdlib="$(python3 - <<'PY'
from pathlib import Path
paths = list(Path('.local/gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/2.2.10').glob('*/kotlin-stdlib-2.2.10.jar'))
assert len(paths) == 1, 'Build :core:classes first to populate the pinned Kotlin cache'
print(paths[0])
PY
)"
classpath="core/build/classes/kotlin/main:$stdlib"
test -f core/build/classes/kotlin/main/cz/garon/pulselane/core/AudioAnalyzer.class
nice -n 10 javac -J-Xmx128m -cp "$classpath" -d .local/tempo-benchmark-classes scripts/TempoBenchmark.java
nice -n 10 java -Xmx512m -XX:ActiveProcessorCount=1 -cp ".local/tempo-benchmark-classes:$classpath" TempoBenchmark "$output"
python3 - "$output" <<'PY'
import hashlib
import json
import sys
from pathlib import Path
path = Path(sys.argv[1])
report = json.loads(path.read_text())
report['analyzer_source_sha256'] = hashlib.sha256(Path('core/src/main/kotlin/cz/garon/pulselane/core/AudioAnalyzer.kt').read_bytes()).hexdigest()
report['compiled_analyzer_sha256'] = hashlib.sha256(Path('core/build/classes/kotlin/main/cz/garon/pulselane/core/AudioAnalyzer.class').read_bytes()).hexdigest()
report['tempo_estimator_source_sha256'] = hashlib.sha256(Path('core/src/main/kotlin/cz/garon/pulselane/core/TempoEstimator.kt').read_bytes()).hexdigest()
report['compiled_tempo_estimator_sha256'] = hashlib.sha256(Path('core/build/classes/kotlin/main/cz/garon/pulselane/core/TempoEstimator.class').read_bytes()).hexdigest()
path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
PY
