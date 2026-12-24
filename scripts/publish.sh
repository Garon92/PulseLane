#!/usr/bin/env bash
# The last step of every release: the newest APK is always on GitHub. Pushes main, creates the release v<version> with
# the APK as PulseLane.apk and downloads it back the way anybody would. garon.cz and the README link to
# https://github.com/Garon92/PulseLane/releases/latest/download/PulseLane.apk, so the repository and the file keep their names.
set -euo pipefail
source "$(dirname "$0")/env.sh"
cd "$PULSE_ROOT"
repo=Garon92/PulseLane
link="https://github.com/$repo/releases/latest/download/PulseLane.apk"
stop() { echo "Not published: $*" >&2; exit 1; }
version="$(sed -n 's/^ *versionName = "\(.*\)"/\1/p' app/build.gradle.kts | head -1)"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || stop "the version $version is not X.Y.Z"
[ "$(git branch --show-current)" = main ] || stop "releases go out from main"
[ -z "$(git status --porcelain)" ] || stop "commit everything first"
work="$(mktemp -d "${TMPDIR:-/tmp}/pulselane-publish.XXXXXX")"
trap 'rm -f "$work/PulseLane.apk" "$work/notes.md" "$work/public.apk"; rmdir "$work"' EXIT
# What changed: the version's entry in the changelog, without its heading.
awk -v heading="## $version" 'index($0, heading " ") == 1 || $0 == heading { on = 1; next } /^## / { on = 0 } on' docs/CHANGELOG.md > "$work/notes.md"
grep -q '[^[:space:]]' "$work/notes.md" || stop "docs/CHANGELOG.md has no entry \"## $version\""

# The newest signed package of this version, built from exactly the sources that are published with it (GPL-3.0).
checkpoint="$(python3 -I - "$version" <<'PY'
import json, subprocess, sys
from pathlib import Path
sources = ["app", "core", "gradle", "build.gradle.kts", "settings.gradle.kts", "gradle.properties"]
for path in sorted(Path(".local/checkpoints").glob("*/manifest.json"), reverse=True):
    manifest = json.loads(path.read_text())
    if manifest["apk"]["version_name"] != sys.argv[1]:
        continue
    state = manifest["git"]["before_build"]
    if state["dirty"]:
        sys.exit(f"Not published: {path.parent.name} was built with uncommitted changes")
    if subprocess.run(["git", "diff", "--quiet", state["commit"], "HEAD", "--", *sources]).returncode:
        sys.exit(f"Not published: the sources changed after {path.parent.name} was built; package again")
    print(path.parent)
    break
PY
)"
[ -n "$checkpoint" ] || stop "no package of $version; run scripts/release-check.sh (or scripts/package-private.sh) first"
cp "$checkpoint/pulselane.apk" "$work/PulseLane.apk"
sum="$(shasum -a 256 "$work/PulseLane.apk" | cut -c1-64)"

python3 scripts/check-public.py
git push origin main
gh release create "v$version" "$work/PulseLane.apk" --repo "$repo" --target "$(git rev-parse HEAD)" \
    --title "PulseLane $version" --notes-file "$work/notes.md" --latest
git fetch --quiet --tags origin
for attempt in 1 2 3 4 5 6; do
    if curl -fsSL --max-time 120 -o "$work/public.apk" "$link" && [ "$(shasum -a 256 "$work/public.apk" | cut -c1-64)" = "$sum" ]; then
        echo "PulseLane $version is public: $link"
        exit 0
    fi
    sleep 10
done
stop "the release exists, but $link does not give this APK yet; check it by hand"
