#!/usr/bin/env python3
"""Build, verify and preserve a private APK checkpoint. Never reads signing passwords."""
import argparse
from collections import Counter
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import uuid
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
LOCAL = ROOT / ".local"
BUILD_TOOLS = "35.0.0"
GRADLE_COMMAND = ["nice", "-n", "10", "./gradlew", "--max-workers=2", "--no-parallel",
                  ":core:test", ":app:assembleRelease", ":app:assembleDebug",
                  ":app:assembleDebugAndroidTest", ":app:lintRelease"]
SOURCE_TREES = ("app", "core", "gradle", "buildSrc", "build-logic")
SOURCE_FILES = ("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
                "gradle.properties", "gradlew", "gradlew.bat", "scripts/env.sh",
                "scripts/ensure-private-signing.py", "scripts/package-private.sh",
                "scripts/package-private.py")


class PackageError(RuntimeError):
    pass


def utc_now():
    return datetime.now(timezone.utc).isoformat(timespec="microseconds").replace("+00:00", "Z")


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def canonical_digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def source_snapshot():
    """Include working-tree inputs, even untracked/ignored assets; exclude generated module output."""
    paths = {ROOT / name for name in SOURCE_FILES if (ROOT / name).exists()}
    for name in SOURCE_TREES:
        base = ROOT / name
        if not base.exists():
            continue
        if base.is_symlink():
            raise PackageError(f"Source directory symlink is not supported: {name}")
        for directory, children, files in os.walk(base, followlinks=False):
            parent = Path(directory)
            if parent == base:
                children[:] = [child for child in children if child not in {"build", ".gradle", ".kotlin"}]
            for child in children:
                if (parent / child).is_symlink():
                    raise PackageError(f"Source directory symlink is not supported: {(parent / child).relative_to(ROOT)}")
            paths.update(parent / name for name in files if name != ".DS_Store")
    hashes, stamps = {}, {}
    for path in sorted(paths):
        if path.is_symlink() or not path.is_file():
            raise PackageError(f"Source input must be a regular file: {path.relative_to(ROOT)}")
        before = path.stat()
        digest = sha256(path)
        after = path.stat()
        stamp = (before.st_dev, before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns)
        if stamp != (after.st_dev, after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns):
            raise PackageError(f"Source changed while hashing: {path.relative_to(ROOT)}")
        relative = path.relative_to(ROOT).as_posix()
        hashes[relative] = {"sha256": digest, "bytes": before.st_size,
                            "executable": bool(before.st_mode & stat.S_IXUSR)}
        stamps[relative] = stamp
    if not hashes or "app/build.gradle.kts" not in hashes or "gradlew" not in hashes:
        raise PackageError("The expected Android/Gradle source tree is missing")
    return hashes, stamps


def require_same_sources(before, after):
    if before != after:
        paths = sorted(path for path in set(before[0]) | set(after[0])
                       if before[0].get(path) != after[0].get(path) or before[1].get(path) != after[1].get(path))
        detail = ", ".join(paths[:12]) + (" …" if len(paths) > 12 else "")
        raise PackageError("Sources changed during packaging; no checkpoint was published: " + detail)


def git_state():
    commit = subprocess.run(["git", "rev-parse", "HEAD"], cwd=ROOT, capture_output=True, text=True, check=True).stdout.strip()
    status = subprocess.run(["git", "status", "--porcelain=v1", "-z", "--untracked-files=all"],
                            cwd=ROOT, capture_output=True, check=True).stdout.decode("utf-8", errors="replace")
    return {"commit": commit, "dirty": bool(status), "status_porcelain_v1_z_entries": status.rstrip("\0").split("\0") if status else []}


def certificate_identity():
    # identity.json contains only the alias and public certificate digest. Do not read the key/props.
    value = json.loads((LOCAL / "signing/identity.json").read_text())
    if not isinstance(value, dict):
        raise PackageError("The local public signing identity has an invalid format")
    digest = value.get("certificate_sha256", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        raise PackageError("The local public signing identity has no valid SHA-256 digest")
    return digest


def run_logged(command, log):
    log.write(("\n$ " + " ".join(command) + "\n").encode())
    log.flush()
    result = subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
    log.flush()
    if result.returncode:
        raise PackageError(f"Command failed with exit code {result.returncode}; see the packaging log")


def copy_stable(source, destination):
    """Copy exclusively; reject an output being replaced/modified during staging."""
    if source.is_symlink() or not source.is_file():
        raise PackageError(f"Expected a regular build output: {source.relative_to(ROOT)}")
    before = source.stat()
    expected = sha256(source)
    destination.parent.mkdir(parents=True, exist_ok=True)
    with source.open("rb") as incoming, destination.open("xb") as outgoing:
        shutil.copyfileobj(incoming, outgoing)
        outgoing.flush()
        os.fsync(outgoing.fileno())
    after = source.stat()
    if (before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns) or sha256(destination) != expected:
        raise PackageError(f"Build output changed during packaging: {source.relative_to(ROOT)}")
    return expected


def write_exclusive(path, content):
    with path.open("x", encoding="utf-8") as stream:
        stream.write(content)
        stream.flush()
        os.fsync(stream.fileno())


def stage_apk(stage, directory, variant, metadata_file, apk_file, require_version=True):
    copy_stable(directory / "output-metadata.json", stage / metadata_file)
    value = json.loads((stage / metadata_file).read_text())
    if not isinstance(value, dict) or not isinstance(value.get("applicationId"), str) or not value["applicationId"]:
        raise PackageError(f"{variant} metadata has no valid applicationId")
    elements = value.get("elements", [])
    if value.get("variantName") != variant or len(elements) != 1 or elements[0].get("filters"):
        raise PackageError(f"Expected exactly one universal {variant} APK in output-metadata.json")
    element = elements[0]
    name = element.get("versionName")
    code = element.get("versionCode")
    if (not isinstance(name, str) or not isinstance(code, int) or isinstance(code, bool) or code < 0 or
            (require_version and (not name or code == 0))):
        raise PackageError(f"{variant} metadata does not contain a valid versionName/versionCode")
    output = element.get("outputFile")
    if not isinstance(output, str) or Path(output).name != output or not output.endswith(".apk"):
        raise PackageError(f"{variant} metadata APK path is invalid")
    apk_hash = copy_stable(directory / output, stage / apk_file)
    return {"version_name": name, "version_code": code, "application_id": value.get("applicationId"),
            "variant": variant, "source_output_file": output, "sha256": apk_hash,
            "bytes": (stage / apk_file).stat().st_size, "file": apk_file, "metadata": metadata_file}


def release_metadata(stage):
    return stage_apk(stage, ROOT / "app/build/outputs/apk/release", "release", "output-metadata.json", "pulselane.apk")


def verify_signature(stage, apksigner, expected=None, apk_file="pulselane.apk", report_file="signature.txt"):
    result = subprocess.run([str(apksigner), "verify", "--verbose", "--print-certs", str(stage / apk_file)],
                            cwd=ROOT, capture_output=True, text=True)
    report = result.stdout + result.stderr
    write_exclusive(stage / report_file, report)
    if result.returncode:
        raise PackageError(f"apksigner rejected the APK signature: {apk_file}")
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F:]+)\s*$", report, re.MULTILINE)
    actual = digests[0].replace(":", "").lower() if len(digests) == 1 else ""
    if not re.fullmatch(r"[0-9a-f]{64}", actual):
        raise PackageError(f"Expected a single valid APK signer: {apk_file}")
    if expected is not None and actual != expected:
        raise PackageError(f"APK certificate does not match the expected signing identity: {apk_file}")
    return {"verified": True, "certificate_sha256": actual, "apksigner_build_tools_version": BUILD_TOOLS,
            "report": report_file}


def archive_android_test_assembly(stage, apksigner, release, private_certificate):
    prefix = "android-instrumentation/"
    debug = stage_apk(stage, ROOT / "app/build/outputs/apk/debug", "debug",
                      prefix + "debug-output-metadata.json", prefix + "debug-app.apk")
    test = stage_apk(stage, ROOT / "app/build/outputs/apk/androidTest/debug", "debugAndroidTest",
                     prefix + "test-output-metadata.json", prefix + "debug-androidTest.apk", require_version=False)
    if (debug["application_id"] != release["application_id"] or
            debug["version_name"] != release["version_name"] or debug["version_code"] != release["version_code"]):
        raise PackageError("Debug app and private release do not describe the same application/version")
    debug["signature"] = verify_signature(stage, apksigner, apk_file=debug["file"], report_file=prefix + "debug-signature.txt")
    test["signature"] = verify_signature(stage, apksigner, debug["signature"]["certificate_sha256"],
                                         apk_file=test["file"], report_file=prefix + "test-signature.txt")
    return {"status": "ASSEMBLED_ONLY", "instrumentation_executed": False,
            "scope": "Compilation, APK packaging and signature checks only; no Android instrumentation tests were run.",
            "debug_app": debug, "test_apk": test,
            "debug_signer_matches_private_release": debug["signature"]["certificate_sha256"] == private_certificate}


def verify_core_tests(stage):
    files = sorted((ROOT / "core/build/test-results/test").glob("TEST-*.xml"))
    if not files:
        raise PackageError("No core test XML reports were produced")
    totals = Counter(tests=0, failures=0, errors=0, skipped=0)
    reports = []
    for source in files:
        destination = stage / "core-tests" / source.name
        digest = copy_stable(source, destination)
        suite = ET.parse(destination).getroot()
        if suite.tag != "testsuite":
            raise PackageError("Unexpected core test XML format")
        counts = {name: int(suite.attrib.get(name, "0")) for name in totals}
        cases = suite.findall("testcase")
        actual = {"tests": len(cases), "failures": sum(len(case.findall("failure")) for case in cases),
                  "errors": sum(len(case.findall("error")) for case in cases),
                  "skipped": sum(len(case.findall("skipped")) for case in cases)}
        if counts != actual or any(number < 0 for number in counts.values()):
            raise PackageError("Core XML totals disagree with individual test cases")
        totals.update(counts)
        reports.append({"file": destination.relative_to(stage).as_posix(), "sha256": digest})
    if totals["tests"] <= totals["skipped"] or totals["failures"] or totals["errors"]:
        raise PackageError("Core tests must contain passing cases and no failures/errors")
    return {**totals, "passed": totals["tests"] - totals["skipped"], "reports": reports,
            "scope": "host JVM core tests; does not prove Android runtime behavior"}


def verify_lint(stage):
    digest = copy_stable(ROOT / "app/build/reports/lint-results-release.xml", stage / "lint-release.xml")
    issues = ET.parse(stage / "lint-release.xml").getroot()
    if issues.tag != "issues":
        raise PackageError("Unexpected release lint XML format")
    counts = Counter(issue.attrib.get("severity", "Unknown") for issue in issues.findall("issue"))
    if counts["Error"] or counts["Fatal"] or counts["Unknown"]:
        raise PackageError("Release lint contains errors, fatal issues or unknown severities")
    return {"variant": "release", "issue_count": sum(counts.values()), "severity_counts": dict(sorted(counts.items())),
            "errors": counts["Error"] + counts["Fatal"], "warnings": counts["Warning"],
            "report": "lint-release.xml", "sha256": digest, "scope": "static analysis"}


def publish_checkpoint(stage, name):
    """Reserve a new directory; exclusively link each artifact and publish the manifest last."""
    destination = LOCAL / "checkpoints" / name
    destination.mkdir(mode=0o700, exist_ok=False)
    try:
        files = sorted(path for path in stage.rglob("*") if path.is_file() and path.name != "manifest.json")
        files.append(stage / "manifest.json")
        for source in files:
            target = destination / source.relative_to(stage)
            target.parent.mkdir(parents=True, exist_ok=True)
            os.link(source, target)  # Fails if a target exists; never replaces an existing file.
            os.chmod(target, 0o444)
        for directory in sorted((path for path in destination.rglob("*") if path.is_dir()), reverse=True):
            os.chmod(directory, 0o555)
        os.chmod(destination, 0o555)
        return destination
    except BaseException:
        # Only this invocation's exclusively created, incomplete destination may be removed.
        for directory in [destination, *(path for path in destination.rglob("*") if path.is_dir())]:
            os.chmod(directory, 0o700)
        shutil.rmtree(destination)
        raise


def package():
    if not os.environ.get("JAVA_HOME") or not os.environ.get("ANDROID_HOME"):
        raise PackageError("Run scripts/package-private.sh so scripts/env.sh supplies the project toolchain")
    apksigner = Path(os.environ["ANDROID_HOME"]) / "build-tools" / BUILD_TOOLS / "apksigner"
    if not apksigner.is_file() or not os.access(apksigner, os.X_OK):
        raise PackageError(f"Pinned build-tools {BUILD_TOOLS} apksigner is unavailable")
    LOCAL.mkdir(exist_ok=True)
    (LOCAL / "logs").mkdir(exist_ok=True)
    (LOCAL / "checkpoints").mkdir(exist_ok=True)
    run_id = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ") + "-" + uuid.uuid4().hex[:8]
    log_path = LOCAL / "logs" / f"package-private-{run_id}.log"
    with (LOCAL / "package-private.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise PackageError("Another private packaging run is already active") from error
        print(f"Building private release. Log: {log_path}", flush=True)
        with log_path.open("xb") as log:
            run_logged([sys.executable, "scripts/ensure-private-signing.py"], log)
            expected_certificate = certificate_identity()
            before = source_snapshot()
            git_before = git_state()
            started = utc_now()
            run_logged(GRADLE_COMMAND, log)
            finished = utc_now()
            require_same_sources(before, source_snapshot())
            git_after = git_state()
            if git_before["commit"] != git_after["commit"]:
                raise PackageError("Git HEAD changed during the build; no checkpoint was published")
            with tempfile.TemporaryDirectory(prefix=".package-private-", dir=LOCAL) as temporary:
                stage = Path(temporary)
                apk = release_metadata(stage)
                signature = verify_signature(stage, apksigner, expected_certificate)
                android_test_assembly = archive_android_test_assembly(stage, apksigner, apk, expected_certificate)
                tests = verify_core_tests(stage)
                lint = verify_lint(stage)
                if certificate_identity() != expected_certificate:
                    raise PackageError("Local signing identity changed during packaging")
                require_same_sources(before, source_snapshot())
                if git_state()["commit"] != git_before["commit"]:
                    raise PackageError("Git HEAD changed during verification; no checkpoint was published")
                log.write(b"\nRelease signature, Android test assembly/signatures, core tests, lint and source snapshots verified.\n")
                log.flush()
                os.fsync(log.fileno())
                copy_stable(log_path, stage / "build.log")
                artifacts = {path.relative_to(stage).as_posix(): {"sha256": sha256(path), "bytes": path.stat().st_size}
                             for path in sorted(stage.rglob("*")) if path.is_file()}
                manifest = {
                    "schema_version": 1, "created_utc": utc_now(), "apk": apk, "signature": signature,
                    "build": {"started_utc": started, "finished_utc": finished, "command": GRADLE_COMMAND,
                              "max_workers": 2, "nice_increment": 10, "log": "build.log", "skip_build": False},
                    "sources": {"sha256": canonical_digest(before[0]), "files": before[0],
                                "unchanged_before_and_after_build_and_verification": True,
                                "file_metadata_continuity_checked": True},
                    "git": {"before_build": git_before, "after_build": git_after},
                    "verification": {"core_tests": tests, "lint": lint, "android_test_assembly": android_test_assembly,
                                     "android_runtime": {"status": "NEOVĚŘENÝ",
                                                         "detail": "This packaging run did not run Android instrumentation, an emulator or a phone. Host build/tests do not prove gameplay, device performance or audio/input latency."}},
                    "artifacts": artifacts,
                }
                write_exclusive(stage / "manifest.json", json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n")
                version_slug = re.sub(r"[^A-Za-z0-9._-]", "_", apk["version_name"])[:64]
                name = f"{run_id}-v{version_slug}-{apk['version_code']}-{apk['sha256'][:16]}"
                checkpoint = publish_checkpoint(stage, name)
        print(f"Private APK checkpoint: {checkpoint}")
        print(f"APK SHA-256: {apk['sha256']}")
        print(f"Core: {tests['passed']} passed, {tests['skipped']} skipped; lint: {lint['errors']} errors, {lint['warnings']} warnings.")
        print("Debug app and Android test APKs archived; instrumentation was assembled, not executed.")
        print("Android runtime: NEOVĚŘENÝ (this run only built and verified host-side evidence).")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.parse_args()  # No skip-build option: every checkpoint requests the complete verification build.
    os.umask(0o077)
    try:
        package()
    except (PackageError, OSError, ValueError, ET.ParseError, subprocess.CalledProcessError) as error:
        print(f"Private APK packaging failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
