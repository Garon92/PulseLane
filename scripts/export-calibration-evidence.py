#!/usr/bin/env python3
"""Snapshot tested APKs and export only this run's explicitly logged calibration evidence."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "cz.garon.pulselane"
SERIAL = "emulator-5580"
PNG_NAMES = {f"{prefix}-{position}.png" for prefix in ("positive", "negative", "negative-preroll")
             for position in ("before", "on-line", "after")}
UUID = r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
EVIDENCE_LINE = re.compile(r"Calibration evidence: (/data/user/0/cz\.garon\.pulselane/cache/calibration-evidence-" + UUID + r")")
UI_EVIDENCE_LINE = re.compile(r"UI evidence: (/data/user/0/cz\.garon\.pulselane/cache/ui-evidence-" + UUID + r")")
LIFECYCLE_EVIDENCE_LINE = re.compile(r"Lifecycle evidence: (/data/user/0/cz\.garon\.pulselane/cache/lifecycle-evidence-" + UUID + r")")
MAP_UI_EVIDENCE_LINE = re.compile(r"Map UI evidence: (/data/user/0/cz\.garon\.pulselane/cache/map-ui-evidence-" + UUID + r")")
FRAME_EVIDENCE_LINE = re.compile(r"Frame metrics evidence: (/data/user/0/cz\.garon\.pulselane/cache/frame-metrics-evidence-" + UUID + r")")
PAUSE_EVIDENCE_LINE = re.compile(r"Pause boundary evidence: (/data/user/0/cz\.garon\.pulselane/cache/pause-boundary-evidence-" + UUID + r")")
MAP_UI_PNG_NAMES = {"original-dialog.png", "history-dialog.png", "error-library.png"}
MAP_UI_DIAGNOSTIC_NAMES = {"failure.png", "reference-before.png", "reference-after.png"}
LIFECYCLE_PNG_NAMES = {"playing-panel.png", "countdown-panel.png"}
UI_PROFILES = {"p100": ("portrait", 1.0), "l100": ("landscape", 1.0), "p150": ("portrait", 1.5)}
UI_SCREENS = ("library", "game", "pause", "results-top", "results-actions")
UI_PNG_NAMES = {f"{profile}-{screen}.png" for profile in UI_PROFILES for screen in UI_SCREENS}
APK_SOURCES = {
    "app.apk": ROOT / "app/build/outputs/apk/debug/app-debug.apk",
    "tests.apk": ROOT / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
}


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def save(path, value):
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(value, indent=2) + "\n")
    temporary.replace(path)


def prepare(folder, args):
    folder.parent.mkdir(parents=True, exist_ok=True)
    folder.mkdir()  # Never merge with an earlier run.
    (folder / "apks").mkdir()
    apks = {}
    for name, source in APK_SOURCES.items():
        destination = folder / "apks" / name
        with source.open("rb") as incoming, destination.open("xb") as outgoing:
            shutil.copyfileobj(incoming, outgoing)
        if destination.stat().st_size == 0:
            raise ValueError("Empty APK snapshot")
        apks[name] = {"source": str(source.relative_to(ROOT)), "path": f"apks/{name}",
                      "bytes": destination.stat().st_size, "sha256": sha256(destination)}
    (folder / "instrumentation.txt").touch(exist_ok=False)
    save(folder / "run.json", {"schema_version": 1, "owner_token": args.token,
                              "started_utc": datetime.now(timezone.utc).isoformat(),
                              "serial": SERIAL, "package": PACKAGE, "profile": args.profile, "suite": args.suite,
                              "boot_timeout_seconds": args.boot_timeout, "apks": apks})
    print(f"{('Gameplay' if args.suite == 'gameplay' else args.suite)} run evidence: {folder}", flush=True)


def logged_directory(text, suite="gameplay"):
    pattern = {"ui": UI_EVIDENCE_LINE, "lifecycle": LIFECYCLE_EVIDENCE_LINE,
               "map-ui": MAP_UI_EVIDENCE_LINE, "frames": FRAME_EVIDENCE_LINE, "pause": PAUSE_EVIDENCE_LINE}.get(suite, EVIDENCE_LINE)
    lines = [line.strip() for line in text.splitlines()]
    if suite in ("map-ui", "frames", "pause"):
        lines = [line.removeprefix("INSTRUMENTATION_STATUS: stream=") for line in lines]
    directories = {match[1] for line in lines if (match := pattern.fullmatch(line))}
    if len(directories) != 1:
        raise ValueError("Expected exactly one evidence directory in this run's instrumentation log")
    return directories.pop()


def complete_map_ui_report(report, files, token):
    if report.get("schema_version") != 1 or report.get("owner_token") != token or report.get("status") != "passed":
        return False
    checks = report.get("checks", {})
    required = {"busy_controls_blocked", "regeneration_preserves_selection_and_difficulty",
                "original_record_and_chart_restored", "stale_launch_refused", "played_chart_matches_visible_set",
                "corrupt_entry_visible_and_blocked", "original_audio_document_and_identity_unchanged"}
    if not isinstance(checks, dict) or any(checks.get(key) is not True for key in required):
        return False
    cleanup = report.get("cleanup", {})
    if not isinstance(cleanup, dict) or any(cleanup.get(key) is not True for key in
            ("activities_and_workers_closed", "fixture_removed", "records_removed")):
        return False
    captures = report.get("captures")
    if not isinstance(captures, list) or len(captures) != 3 or any(not isinstance(c, dict) for c in captures):
        return False
    names = [capture.get("file") for capture in captures]
    if any(not isinstance(name, str) for name in names) or set(names) != MAP_UI_PNG_NAMES:
        return False
    for capture in captures:
        metadata = files.get(capture["file"], {})
        width, height = capture.get("width"), capture.get("height")
        if type(width) is not int or type(height) is not int or not 0 < width <= 8192 or not 0 < height <= 8192:
            return False
        if capture.get("exact_static_rgb") is not True or type(capture.get("attempt")) is not int or not 1 <= capture["attempt"] <= 6:
            return False
        rect = capture.get("target_rect")
        if not isinstance(rect, list) or len(rect) != 4 or any(type(value) is not int for value in rect):
            return False
        if not (0 <= rect[0] < rect[2] <= width and 0 <= rect[1] < rect[3] <= height):
            return False
        if metadata.get("sha256") != capture.get("sha256") or metadata.get("dimensions") != [width, height]:
            return False
    return True


def complete_report(report, files):
    observations = report.get("observations")
    if report.get("status") != "passed" or report.get("physical_speaker_latency_verified") is not False or not isinstance(observations, list):
        return False
    pictures = [item for item in observations if isinstance(item, dict) and "image" in item]
    offsets = [item for item in observations if isinstance(item, dict) and "offset_ms" in item]

    def numbers(item, keys):
        return isinstance(item, dict) and all(isinstance(item.get(key), (int, float)) and
            not isinstance(item[key], bool) and math.isfinite(item[key]) for key in keys)

    if len(pictures) != 9 or any(not isinstance(item["image"], str) for item in pictures) or \
            {item["image"] for item in pictures} != PNG_NAMES or len(offsets) != 2 or \
            any(not numbers(item, ("offset_ms", "target_audio_seconds", "target_uptime_ms", "delivery_uptime_ms")) for item in offsets):
        return False
    if {item["offset_ms"] for item in offsets} != {-200, 200}:
        return False
    reference_keys = ("anchor_media_us", "anchor_system_nanos", "rate", "sampled_system_nanos", "sampled_uptime_ms")
    return all(numbers(item, ("requested_uptime_ms", "capture_started_uptime_ms", "capture_finished_uptime_ms",
                               "hit_line_y", "note_center_y", "height")) for item in pictures) and \
        all(numbers(item.get(key), reference_keys) for item in offsets for key in ("native_reference", "native_reference_after")) and \
        set(files) == PNG_NAMES | {"report.json"}


def complete_ui_report(report, files, token):
    if report.get("schema_version") != 1 or report.get("status") != "passed" or \
            report.get("owner_token") != token or report.get("full_display_capture") is not True or report.get("error") is not None:
        return False
    if not isinstance(report.get("cleanup"), dict) or any(report["cleanup"].get(key) is not True
            for key in ("font_restored", "activities_closed", "fixture_removed", "records_removed")):
        return False
    profiles, captures = report.get("profiles"), report.get("captures")
    if not isinstance(profiles, list) or len(profiles) != len(UI_PROFILES) or \
            not all(isinstance(item, dict) and isinstance(item.get("id"), str) for item in profiles) or \
            {item.get("id") for item in profiles} != set(UI_PROFILES):
        return False
    for item in profiles:
        orientation, scale = UI_PROFILES[item["id"]]
        if item.get("requested_orientation") != orientation or type(item.get("requested_font_scale")) not in (int, float) or \
                item.get("requested_font_scale") != scale or item.get("verified") is not True:
            return False
    expected = len(UI_PNG_NAMES)
    if not isinstance(captures, list) or len(captures) not in (expected, expected + 1) or \
            not all(isinstance(item, dict) and isinstance(item.get("file"), str) for item in captures):
        return False
    normal = [item for item in captures if item.get("file") != "failure.png"]
    if len(normal) != expected or {item.get("file") for item in normal} != UI_PNG_NAMES or \
            not UI_PNG_NAMES | {"report.json"} <= set(files) or set(files) - UI_PNG_NAMES - {"report.json", "failure.png"}:
        return False
    for item in normal:
        name = item["file"]
        if not isinstance(item.get("profile"), str) or item.get("profile") not in UI_PROFILES or item.get("screen") not in UI_SCREENS or \
                name != f'{item["profile"]}-{item["screen"]}.png' or item.get("sha256") != files[name]["sha256"]:
            return False
        if [item.get("width"), item.get("height")] != files[name].get("dimensions"):
            return False
        if files[name]["dimensions"] != ([1200, 540] if item["profile"] == "l100" else [540, 1200]):
            return False
        first, last = item.get("started_uptime_ms"), item.get("finished_uptime_ms")
        if any(not isinstance(value, (int, float)) or isinstance(value, bool) or not math.isfinite(value)
               for value in (first, last)) or not 0 <= first <= last:
            return False
        if not isinstance(item.get("before"), dict) or not isinstance(item.get("after"), dict):
            return False
    return True


def lifecycle_captures(report):
    if not isinstance(report, dict) or not isinstance(report.get("phases"), list):
        return []
    return [phase["screenshot"] for phase in report["phases"]
            if isinstance(phase, dict) and isinstance(phase.get("screenshot"), dict)]


def complete_lifecycle_report(report, files, token):
    if report.get("schema_version") != 1 or report.get("status") != "passed" or report.get("owner_token") != token:
        return False
    cleanup = report.get("cleanup")
    if not isinstance(cleanup, dict) or any(cleanup.get(key) is not True for key in (
            "panel_closed", "activities_and_audio_closed", "callbacks_removed", "owned_record_removed", "owned_fixture_removed")):
        return False
    phases = report.get("phases")
    if not isinstance(phases, list) or len(phases) != 2 or not all(isinstance(p, dict) and isinstance(p.get("id"), str) for p in phases) or \
            {p.get("id") for p in phases} != {"playing", "countdown"}:
        return False
    preconditions = ("requested_phase_before", "transport_precondition", "systemui_active", "same_resumed_without_onPause",
                     "actual_focus_loss_callback", "loss_before_countdown_end", "no_other_audio_interruption")
    assertions = ("auto_paused", "counts_frozen_since_focus_loss", "audio_and_counts_frozen",
                  "no_automatic_resume", "same_session_explicit_resume", "resumed_input_scored")
    for phase in phases:
        if phase.get("status") != "passed" or phase.get("error") is not None:
            return False
        for field, keys in (("preconditions", preconditions), ("assertions", assertions)):
            if not isinstance(phase.get(field), dict) or any(phase[field].get(key) is not True for key in keys):
                return False
        capture = phase.get("screenshot")
        if capture is not None:
            if not isinstance(capture, dict) or capture.get("file") != f'{phase["id"]}-panel.png':
                return False
            saved = files.get(capture["file"], {})
            if capture.get("sha256") != saved.get("sha256") or \
                    [capture.get("width"), capture.get("height")] != saved.get("dimensions"):
                return False
    names = {capture.get("file") for capture in lifecycle_captures(report)}
    return set(files) == names | {"report.json"}


def owned_device(token):
    owned = subprocess.run(["bash", str(ROOT / "scripts/emulator.sh"), "owned", "--owner-token", token],
                           cwd=ROOT, timeout=15, capture_output=True)
    if owned.returncode:
        raise ValueError("Run no longer owns this emulator; refusing guest setting/process access")
    adb = Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"
    deadline = time.monotonic() + 30
    def device(*command):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("Owned guest operation exceeded 30 seconds")
        return subprocess.run([str(adb), "-s", SERIAL, "shell", *command], timeout=min(10, remaining),
                              check=True, capture_output=True).stdout.decode().strip()
    if device("am", "get-current-user") != "0":
        raise ValueError("UI QA requires the owned emulator's user 0")
    return device


def read_font(device):
    values = [line.removeprefix("font_scale=") for line in device("settings", "--user", "0", "list", "system").splitlines()
              if line.startswith("font_scale=")]
    if len(values) > 1:
        raise ValueError("Duplicate font_scale setting")
    value = values[0] if values else None
    if value is not None and (not re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", value) or not 0 < float(value) <= 10):
        raise ValueError("Unexpected original font_scale value; refusing to change it")
    return {"exists": value is not None, "value": value}


def ui_processes(device):
    return [name.strip() for name in device("ps", "-A", "-o", "NAME").splitlines()
            if any(name.strip() == package or name.strip().startswith(package + ":")
                   for package in (PACKAGE, PACKAGE + ".test"))]


def font_action(folder, args):
    metadata = json.loads((folder / "run.json").read_text())
    if args.suite != "ui" or metadata.get("suite") != "ui" or metadata["owner_token"] != args.token:
        raise ValueError("Guest font operations require this exact UI run")
    action = {"finished_utc": datetime.now(timezone.utc).isoformat(), "passed": False}
    metadata[args.action.replace("-", "_")] = action
    try:
        # A failure before backup cannot have started the UI test; never invent an original value.
        if args.action == "restore-font" and "original_font_scale" not in metadata:
            action.update(passed=True, skipped="No font backup; UI instrumentation was not enabled")
        else:
            device = owned_device(args.token)
            if args.action == "backup-font":
                if "original_font_scale" in metadata:
                    raise ValueError("Refusing to replace the original font backup")
                metadata["original_font_scale"] = read_font(device)
                action["passed"] = True
            elif args.action == "quiesce-ui":
                device("am", "force-stop", PACKAGE)
                device("am", "force-stop", PACKAGE + ".test")
                remaining = ui_processes(device)
                deadline = time.monotonic() + 5
                while remaining and time.monotonic() < deadline:
                    time.sleep(.1)
                    remaining = ui_processes(device)
                if remaining:
                    raise ValueError("UI process remains after force-stop: " + repr(remaining))
                action["passed"] = True
            elif args.action == "restore-font":
                if metadata.get("quiesce_ui", {}).get("passed") is not True or ui_processes(device):
                    raise ValueError("Instrumentation is not quiescent; refusing competing font writes")
                original = metadata["original_font_scale"]
                if original["exists"]:
                    device("settings", "--user", "0", "put", "system", "font_scale", original["value"])
                else:
                    device("settings", "--user", "0", "delete", "system", "font_scale")
                action["readback"] = read_font(device)
                if action["readback"] != original:
                    raise ValueError("Original font_scale existence/value was not restored")
                action["passed"] = True
    except (OSError, ValueError, KeyError, subprocess.SubprocessError, TimeoutError) as error:
        action["error"] = str(error)
    save(folder / "run.json", metadata)
    if not action["passed"]:
        print(f'{args.action}: {action.get("error")}', file=sys.stderr)
    return 0 if action["passed"] else 1


def export(folder, args):
    metadata = json.loads((folder / "run.json").read_text())
    if metadata["owner_token"] != args.token:
        raise ValueError("Run metadata token mismatch")
    if metadata.get("suite", "gameplay") != args.suite:
        raise ValueError("Run suite mismatch")
    evidence = {"original_exit_code": args.run_exit, "instrumentation_started": args.instrumentation_started,
                "finished_utc": datetime.now(timezone.utc).isoformat(), "files": {}, "errors": []}
    metadata[{"gameplay": "calibration_export", "imports": "imports_export", "records": "records_export", "maps": "maps_export", "map-ui": "map_ui_export", "frames": "frames_export", "pause": "pause_export",
              "pause-seek": "pause_seek_export", "pcm-cache": "pcm_cache_export", "pcm-compatibility": "pcm_compatibility_export", "pcm-output": "pcm_output_export", "pcm-output-high-rate": "pcm_output_high_rate_export", "pcm-fractional": "pcm_fractional_export", "pcm-formats": "pcm_formats_export", "pcm-player": "pcm_player_export", "pcm-guarded": "pcm_guarded_export", "pcm-silent": "pcm_silent_export", "pcm-game-pause": "pcm_game_pause_export", "pcm-game-end": "pcm_game_end_export", "pcm-game-silent-end": "pcm_game_silent_end_export", "pcm-app-compatibility": "pcm_app_compatibility_export", "pcm-startup": "pcm_startup_export", "lifecycle": "lifecycle_export", "ui": "ui_export"}[args.suite]] = evidence
    try:
        evidence["apk_snapshots_unchanged"] = all(sha256(folder / item["path"]) == item["sha256"]
                                                  for item in metadata["apks"].values())
        if not evidence["apk_snapshots_unchanged"]:
            raise ValueError("Tested APK snapshots changed during the run")
        log = folder / "instrumentation.txt"
        evidence["instrumentation_sha256"] = sha256(log)
        if not args.instrumentation_started:
            raise ValueError("Instrumentation did not start; no device evidence will be read")
        if log.stat().st_size > 4 * 1024 * 1024:
            raise ValueError("Instrumentation log exceeds export budget")
        text = log.read_text(errors="replace")
        if args.suite == "pcm-app-compatibility":
            from pcm_app_batch_evidence import export_batch
            export_batch(ROOT, folder, args, text, evidence, complete_lifecycle_report)
            save(folder / "run.json", metadata)
            for error in evidence["errors"]:
                print(f"PCM application batch evidence: {error}", file=sys.stderr)
            return 0 if evidence.get("complete_pass_report") else 1
        if args.suite in ("imports", "records", "maps", "pause-seek", "pcm-cache", "pcm-compatibility", "pcm-output", "pcm-output-high-rate", "pcm-fractional", "pcm-formats", "pcm-player", "pcm-guarded", "pcm-silent", "pcm-game-pause", "pcm-game-end", "pcm-game-silent-end", "pcm-startup"):
            count, classes = {
                "imports": (8, ("ImportInstrumentedTest",)),
                "records": (4, ("ScoreStoreInstrumentedTest", "ScoreStorePublicationInstrumentedTest")),
                "maps": (6, ("MapHistoryInstrumentedTest",)),
                "pause-seek": (4, ("GamePauseSeekInstrumentedTest",)),
                "pcm-cache": (1, ("PcmAudioFileInstrumentedTest",)),
                "pcm-compatibility": (1, ("PlayablePcmDecoderInstrumentedTest",)),
                "pcm-output": (2, ("PcmOutputAdapterInstrumentedTest", "PcmAudioTrackGuardedInstrumentedTest")),
                "pcm-output-high-rate": (1, ("PcmOutputAdapterInstrumentedTest",)),
                "pcm-fractional": (1, ("Pcm48kCacheInstrumentedTest",)),
                "pcm-formats": (1, ("PcmFormatsInstrumentedTest",)),
                "pcm-player": (1, ("PcmAudioTrackPlayerInstrumentedTest",)),
                "pcm-guarded": (3, ("PcmAudioTrackGuardedInstrumentedTest",)),
                "pcm-silent": (1, ("PcmSilentPostrollInstrumentedTest",)),
                "pcm-game-pause": (1, ("GamePcmPauseBoundaryInstrumentedTest",)),
                "pcm-game-end": (2, ("GamePcmEndFlowInstrumentedTest",)),
                "pcm-game-silent-end": (1, ("GamePcmEndFlowInstrumentedTest",)),
                "pcm-startup": (1, ("PcmAudioTrackStartupInstrumentedTest",)),
            }[args.suite]
            evidence["complete_pass_report"] = args.run_exit == 0 and bool(re.search(rf'^OK \({count} tests?\)', text, re.M)) and \
                not re.search(r'^INSTRUMENTATION_STATUS_CODE: -[1-9]', text, re.M) and \
                all(f'INSTRUMENTATION_STATUS: class=cz.garon.pulselane.{name}' in text for name in classes)
            if not evidence["complete_pass_report"]:
                evidence["errors"].append(f"Expected {count} successful {args.suite} tests; no calibration export is required")
            save(folder / "run.json", metadata)
            return 0 if evidence["complete_pass_report"] else 1
        remote = logged_directory(text, args.suite)
        evidence["device_directory"] = remote
        # Check the same owner token here too, even if this helper is called directly.
        owned = subprocess.run(["bash", str(ROOT / "scripts/emulator.sh"), "owned", "--owner-token", args.token],
                               cwd=ROOT, timeout=15, capture_output=True)
        if owned.returncode:
            raise ValueError("Run no longer owns this emulator; no device evidence will be read")
        adb = Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"
        deadline = time.monotonic() + 90

        def device(*command):
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("Calibration export exceeded 90 seconds")
            return subprocess.run([str(adb), "-s", SERIAL, "exec-out", "run-as", PACKAGE, *command],
                                  timeout=min(10, remaining), check=True, capture_output=True).stdout

        canonical_root = device("readlink", "-f", remote).decode().strip()
        # Android may resolve the user-0 alias to /data/data; permit only this
        # exact equivalent package + UUID directory, never an arbitrary prefix.
        allowed_roots = {remote, remote.replace("/data/user/0/", "/data/data/", 1)}
        if canonical_root not in allowed_roots:
            raise ValueError("Evidence directory resolves outside the exact logged directory")
        evidence["canonical_device_directory"] = canonical_root
        destination = folder / ({"ui": "ui", "lifecycle": "lifecycle", "map-ui": "map-ui", "frames": "frames", "pause": "pause"}.get(args.suite, "calibration"))
        destination.mkdir()
        report = None
        samples = None
        names = {"ui": UI_PNG_NAMES, "lifecycle": LIFECYCLE_PNG_NAMES, "map-ui": MAP_UI_PNG_NAMES,
                 "frames": {"samples.json"}, "pause": set()}.get(args.suite, PNG_NAMES)
        optional_names = ["failure.png"] if args.suite == "ui" else sorted(MAP_UI_DIAGNOSTIC_NAMES) if args.suite == "map-ui" else []
        for name in ["report.json", *sorted(names), *optional_names]:
            try:
                path = f"{remote}/{name}"
                if name in optional_names or (args.suite == "lifecycle" and name != "report.json"):
                    # exec-out may return adb exit 0 even when a guest command fails.
                    # The test declares completed captures in its atomic report; only
                    # request this optional file when it is explicitly declared there.
                    captures = lifecycle_captures(report) if args.suite == "lifecycle" else report.get(
                        "diagnostics" if args.suite == "map-ui" else "captures") if isinstance(report, dict) else None
                    if not isinstance(captures, list) or not any(
                            isinstance(item, dict) and item.get("file") == name for item in captures):
                        continue
                if device("readlink", "-f", path).decode().strip() != f"{canonical_root}/{name}":
                    raise ValueError("Evidence file resolves outside its allowlisted path")
                device("test", "-f", path)
                size = int(device("stat", "-c", "%s", path).decode().strip())
                # UI records at most six presentation attempts for each screen in each profile.
                # Keep the smaller original calibration report budget unchanged.
                budget = (4 if args.suite == "ui" else 1) * 1024 * 1024 if name == "report.json" else 8 * 1024 * 1024
                if args.suite == "frames":
                    budget = 512 * 1024 if name == "report.json" else 4 * 1024 * 1024
                if args.suite == "pause":
                    budget = 256 * 1024
                if not 0 < size <= budget:
                    raise ValueError("Evidence file exceeds its size budget")
                data = device("head", "-c", str(size + 1), path)
                if len(data) != size:
                    raise ValueError("Evidence file changed during export")
                with (destination / name).open("xb") as output:
                    output.write(data)
                evidence["files"][name] = {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
                if name == "report.json":
                    report = json.loads(data)
                elif args.suite == "frames" and name == "samples.json":
                    # Parse the same raw bytes whose SHA and size are recorded above.
                    samples = json.loads(data)
                elif not (data.startswith(b"\x89PNG\r\n\x1a\n") and len(data) >= 33 and
                          data[12:16] == b"IHDR" and all(0 < v <= 8192 for v in struct.unpack(">II", data[16:24])) and
                          data.endswith(b"\x00\x00\x00\x00IEND\xaeB`\x82")):
                    raise ValueError("Incomplete or malformed PNG")
                elif args.suite in ("ui", "lifecycle", "map-ui"):
                    evidence["files"][name]["dimensions"] = list(struct.unpack(">II", data[16:24]))
            except (OSError, ValueError, subprocess.SubprocessError, TimeoutError) as error:
                evidence["errors"].append(f"{name}: {error}")
        evidence["report_status"] = report.get("status") if isinstance(report, dict) else None
        if args.suite == "frames":
            from frame_metrics_validation import complete_frame_report
            native_pass = args.run_exit == 0 and bool(re.search(r'^OK \(1 test\)', text, re.M)) and \
                not re.search(r'^INSTRUMENTATION_STATUS_CODE: -[1-9]', text, re.M) and \
                'INSTRUMENTATION_STATUS: class=cz.garon.pulselane.GameFrameMetricsInstrumentedTest' in text
            evidence["complete_pass_report"] = isinstance(report, dict) and isinstance(samples, dict) and \
                not evidence["errors"] and native_pass and complete_frame_report(report, samples, evidence["files"], args.token)
        elif args.suite == "pause":
            from pause_boundary_validation import complete_pause_report
            native_pass = args.run_exit == 0 and bool(re.search(r'^OK \(1 test\)', text, re.M)) and \
                not re.search(r'^INSTRUMENTATION_STATUS_CODE: -[1-9]', text, re.M) and \
                'INSTRUMENTATION_STATUS: class=cz.garon.pulselane.GamePauseBoundaryInstrumentedTest' in text
            evidence["complete_pass_report"] = isinstance(report, dict) and not evidence["errors"] and native_pass and \
                complete_pause_report(report, evidence["files"], args.token)
        elif args.suite == "map-ui":
            native_pass = args.run_exit == 0 and bool(re.search(r'^OK \(1 test\)', text, re.M)) and \
                not re.search(r'^INSTRUMENTATION_STATUS_CODE: -[1-9]', text, re.M) and \
                'INSTRUMENTATION_STATUS: class=cz.garon.pulselane.MapHistoryUiInstrumentedTest' in text
            evidence["complete_pass_report"] = isinstance(report, dict) and not evidence["errors"] and native_pass and \
                complete_map_ui_report(report, evidence["files"], args.token)
        elif args.suite == "lifecycle":
            native_pass = args.run_exit == 0 and bool(re.search(r'^OK \(1 test\)', text, re.M)) and \
                not re.search(r'^INSTRUMENTATION_STATUS_CODE: -[1-9]', text, re.M) and \
                'INSTRUMENTATION_STATUS: class=cz.garon.pulselane.GameWindowFocusInstrumentedTest' in text
            evidence["complete_pass_report"] = isinstance(report, dict) and not evidence["errors"] and native_pass and \
                complete_lifecycle_report(report, evidence["files"], args.token)
        else:
            evidence["complete_pass_report"] = isinstance(report, dict) and not evidence["errors"] and (
                complete_ui_report(report, evidence["files"], args.token) if args.suite == "ui" else complete_report(report, evidence["files"]))
        if not evidence["complete_pass_report"]:
            evidence["errors"].append("Report is failed, partial or missing required observations/PNGs")
    except (OSError, ValueError, KeyError, subprocess.SubprocessError, TimeoutError) as error:
        evidence["errors"].append(str(error))
    save(folder / "run.json", metadata)
    label = "Calibration" if args.suite == "gameplay" else args.suite
    print(f"{label} export: {folder}; complete={evidence.get('complete_pass_report', False)}", flush=True)
    for error in evidence["errors"]:
        print(f"{label} evidence: {error}", file=sys.stderr)
    return 0 if evidence.get("complete_pass_report") else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "export", "backup-font", "quiesce-ui", "restore-font"))
    parser.add_argument("--token", required=True)
    parser.add_argument("--profile", choices=("standard", "compact"), default="standard")
    parser.add_argument("--boot-timeout", type=int, default=180)
    parser.add_argument("--run-exit", type=int)
    parser.add_argument("--instrumentation-started", action="store_true")
    parser.add_argument("--suite", choices=("gameplay", "imports", "records", "maps", "map-ui", "frames", "pause", "pause-seek", "pcm-cache", "pcm-compatibility", "pcm-output", "pcm-output-high-rate", "pcm-fractional", "pcm-formats", "pcm-player", "pcm-guarded", "pcm-silent", "pcm-game-pause", "pcm-game-end", "pcm-game-silent-end", "pcm-app-compatibility", "pcm-startup", "lifecycle", "ui"), default="gameplay")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-f0-9]{32}", args.token) or not 180 <= args.boot_timeout <= 600:
        parser.error("Invalid owner token or boot budget")
    if args.action == "export" and (args.run_exit is None or not 0 <= args.run_exit <= 255):
        parser.error("Export requires --run-exit 0..255")
    folder = ROOT / ".local/gameplay-runs" / args.token
    if args.action == "prepare":
        prepare(folder, args)
        return 0
    if args.action in ("backup-font", "quiesce-ui", "restore-font"):
        return font_action(folder, args)
    return export(folder, args)


if __name__ == "__main__":
    sys.exit(main())
