"""Offline, fixed-input runtime smoke test; never opens a network connection."""
import json
import pathlib
import platform
import subprocess
import sys
import time
import zipfile

bundle, quickjs = sys.argv[1:3]
sys.path.insert(0, bundle)
from yt_dlp.version import __version__ as yt_version
from yt_dlp_ejs._version import __version__ as ejs_version

with zipfile.ZipFile(bundle) as archive:
    library = archive.read("yt_dlp_ejs/yt/solver/lib.min.js").decode()
    core = archive.read("yt_dlp_ejs/yt/solver/core.min.js").decode()
script = pathlib.Path("runtime-check.js")
# Put together as yt-dlp does it (extractor/youtube/jsc/_builtin/ejs.py): the core asks for its two libraries by name.
script.write_text(library + "\nfunction require(name) { return (lib?.lib ?? lib)[name]; }\n" + core +
    '\nconsole.log(JSON.stringify({answer:[6,7].reduce((a,b)=>a*b),ejs:typeof jsc.default,library:typeof require("meriyah").parse}));',
    encoding="utf-8")
try:
    result = subprocess.run([quickjs, "--script", str(script)], check=True, capture_output=True, text=True, timeout=20)
    evidence = json.loads(result.stdout)
    assert evidence == {"answer": 42, "ejs": "function", "library": "function"}
finally:
    script.unlink(missing_ok=True)
# A harmless stderr line must not corrupt structured stdout. Actual yt-dlp codec
# warnings can occur despite --no-warnings; keep this regression independent of YouTube.
print("Runtime diagnostic: stderr is independent from structured stdout", file=sys.stderr, flush=True)
print(json.dumps({"python": platform.python_version(), "ytDlp": yt_version, "ejs": ejs_version,
                  "quickJsEjsLoaded": True, "challengeScope": "Loads both EJS scripts; not a live YouTube signature proof"}), flush=True)
if "--wait-for-cancel" in sys.argv:
    # The cancellation test must terminate this descendant as well as the launcher.
    child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(120)"])
    pathlib.Path("child.pid").write_text(str(child.pid), encoding="ascii")
    time.sleep(120)
