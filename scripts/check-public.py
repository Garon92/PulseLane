#!/usr/bin/env python3
"""Everything pushed from here is public at once, history included: refuse private things before they leave.

Usage: scripts/check-public.py            commits of HEAD that origin does not have yet
       scripts/check-public.py --push     the refs on standard input, as scripts/hooks/pre-push gets them from git

Reads every commit and file version of the push, not just the last one: a line removed by a later commit still shows in
the history. Refuses addresses other than GitHub's noreply ones, APKs, keys, recordings, local folders, home paths,
private keys, tokens, and the words in .local/private-words.txt (one per line, # for notes; the list stays on this
computer). Prints where, never the word itself.
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WORDS = ROOT / ".local/private-words.txt"
ADDRESS = re.compile(r"(\d+\+)?[\w-]+@users\.noreply\.github\.com|noreply@github\.com")
FORBIDDEN = re.compile(r"(^|/)(\.local|\.tools|test-data)/|(^|/)(local\.properties|\.env[^/]*)$|"
                       r"\.(apk|aab|jks|keystore|p12|pem|mp3|m4a|flac|ogg|wav|mp4|hprof)$", re.I)
ALLOWED = {"app/src/main/res/raw/menu_theme.mp3"}  # our own synthetic tune
FOREIGN = "app/src/main/assets/runtime/"  # third-party files and licences, unchanged
SECRETS = [(re.compile(r"/Users/\w|/home/[a-z]"), "a home folder path"), (re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY"), "a private key"),
           (re.compile(r"\bgh[pousr]_\w{20}|\bgithub_pat_\w{20}"), "a GitHub token")]


def git(*arguments, data=None):
    return subprocess.run(["git", "-C", str(ROOT), *arguments], check=True, capture_output=True, input=data).stdout


def private_words():
    if not WORDS.is_file():
        print(f"Note: no {WORDS.relative_to(ROOT)}, private words are not checked.")
        return None
    words = [line.strip() for line in WORDS.read_text(encoding="utf-8").splitlines() if line.strip() and not line.startswith("#")]
    return re.compile(r"(?<!\w)(?:" + "|".join(map(re.escape, words)) + r")(?!\w)", re.I) if words else None


def blobs(revisions):
    """Every file version the push brings: (path, content)."""
    names = dict(line.split(" ", 1) for line in git("rev-list", "--objects", *revisions).decode().splitlines() if " " in line)
    stream = git("cat-file", "--batch", data="\n".join(names).encode() + b"\n") if names else b""
    at = 0
    while at < len(stream):
        end = stream.index(b"\n", at)
        sha, kind, size = stream[at:end].decode().split()
        content = stream[end + 1:end + 1 + int(size)]
        at = end + 2 + int(size)
        if kind == "blob":
            yield names[sha], content


def problems(revisions, tags):
    words = private_words()
    checks = SECRETS + ([(words, "a private word")] if words else [])
    for tag in tags:
        tagger = git("for-each-ref", "--format=%(taggeremail:trim)", tag).decode().strip()
        if tagger and not ADDRESS.fullmatch(tagger):
            yield f"{tag}: the tagger's address is not a GitHub noreply address"
    for record in git("log", "--format=%h%x00%ae%x00%ce%x00%an%x00%B%x01", *revisions).decode().split("\x01"):
        if not record.strip():
            continue
        commit, author, committer, name, message = record.strip("\n").split("\0")
        if not (ADDRESS.fullmatch(author) and ADDRESS.fullmatch(committer)):
            yield f"commit {commit}: an address other than GitHub's noreply (this clone needs its own git identity, see AGENTS.md)"
        for pattern, what in checks:
            if pattern.search(name + "\n" + message):
                yield f"commit {commit}: {what} in its message or author"
    for path, content in blobs(revisions):
        if FORBIDDEN.search(path) and path not in ALLOWED:
            yield f"{path}: this kind of file stays on this computer"
        for pattern, what in checks:
            if pattern.search(path):
                yield f"{what} in the name of a file in {Path(path).parent}"
        if path.startswith(FOREIGN) or b"\0" in content[:4096]:
            continue
        for number, line in enumerate(content.decode("utf-8", "replace").splitlines(), 1):
            for pattern, what in checks:
                if pattern.search(line):
                    yield f"{path}:{number}: {what}"


def main():
    heads, tags = ["HEAD"], []
    if sys.argv[1:] == ["--push"]:
        refs = [line.split() for line in sys.stdin.read().splitlines()]
        refs = [ref for ref in refs if set(ref[1]) != {"0"}]  # a deleted ref brings nothing
        heads, tags = [ref[1] for ref in refs], [ref[0] for ref in refs if ref[0].startswith("refs/tags/")]
        if not heads:
            return
    elif sys.argv[1:]:
        sys.exit(__doc__)
    found = list(dict.fromkeys(problems([*heads, "--not", "--remotes=origin"], tags)))
    if found:
        sys.exit("Not for the public repository:\n  " + "\n  ".join(found[:40]) + (f"\n  … and {len(found) - 40} more" if len(found) > 40 else ""))
    print("Nothing private in what would be pushed.")


if __name__ == "__main__":
    main()
