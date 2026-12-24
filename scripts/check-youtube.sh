#!/usr/bin/env bash
# Is the bundled YouTube downloader still current? YouTube changes its page every few weeks, and the app's yt-dlp is pinned
# in the APK, so import by link can stop working without any change here. Reads the description of one public CC-BY film
# (Blender Foundation) with the app's own format choice; downloads no audio. Takes a few seconds.
#   0  the downloader solves YouTube's current protection
#   1  it does not, or the film cannot be read: replace app/src/main/assets/runtime/yt-dlp (docs/EMBEDDED_RUNTIME.md)
#   2  not checked: no network, Python 3.11+ or JavaScript runtime (node 22+, deno) on this computer
# Usage: scripts/check-youtube.sh [another yt-dlp zipapp to check instead of the bundled one]
set -uo pipefail
other="${1:+$(cd "$(dirname "$1")" && pwd)/$(basename "$1")}"
cd "$(dirname "$0")/.."
program="${other:-app/src/main/assets/runtime/yt-dlp}"
film="https://www.youtube.com/watch?v=YE7VzlLtp-4"
python="$(command -v python3.12 || command -v python3.11 || command -v python3.13)" || { echo "not checked: no Python 3.11+"; exit 2; }
bundled="$("$python" -I "$program" --ignore-config --version 2> /dev/null)"
if command -v node > /dev/null; then js="node:$(command -v node)"; elif command -v deno > /dev/null; then js="deno:$(command -v deno)"
else echo "not checked: no node or deno"; exit 2; fi
curl -sS -m 10 -o /dev/null "https://www.youtube.com/generate_204" 2> /dev/null || { echo "not checked: YouTube is not reachable"; exit 2; }
newest="$(curl -sS -m 10 https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest 2> /dev/null |
    "$python" -I -c 'import json, sys; print(json.load(sys.stdin).get("tag_name", ""))' 2> /dev/null)"
format="$("$python" -I - <<'PY'
import re
text = open("app/src/main/java/cz/garon/pulselane/EmbeddedAudioDownloader.kt").read()
print("".join(re.findall(r'"([^"]*)"', re.search(r"const val AUDIO_FORMAT = (.*?)\n\n", text, re.S).group(1))))
PY
)"
out="$("$python" -I "$program" --ignore-config --no-cache-dir --no-playlist --simulate --socket-timeout 15 \
    --no-js-runtimes --js-runtimes "$js" --format "$format" --print "FILM %(duration)s s, format %(format_id)s %(ext)s %(audio_channels)s ch" "$film" 2>&1)"
line="$(grep '^FILM' <<< "$out")"
echo "yt-dlp $bundled, newest release ${newest:-unknown}; ${line:-the film could not be read}"
if [ -z "$line" ] || grep -qi "challenge solving failed\|formats may be missing" <<< "$out"; then
    echo "BROKEN: the bundled downloader does not solve YouTube's current protection"; grep -i "error\|challenge" <<< "$out" | head -3 | cut -c1-200; exit 1
fi
[ -z "$newest" ] || [ "$newest" = "$bundled" ] || echo "works, but a newer release exists"
exit 0
