"""Fixed six-method PCM application batch; no discovery of unlogged guest files."""
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import time

METHODS = {
    ("GamePcmPauseBoundaryInstrumentedTest", "pendingNoteSurvivesPcmPauseQueueGapAndActualResumedTap"),
    ("GamePcmEndFlowInstrumentedTest", "normalTailCurrentTapSavesThenRetryReusesPreparedPcm"),
    ("GamePcmEndFlowInstrumentedTest", "calibratedLastNoteAfterReplayPublishesCompletedRecord"),
    ("GamePcmCompatibilityInstrumentedTest", "metadataMonoLabelActualHitAndRetryRetainPreparedOwner"),
    ("GamePcmCompatibilityInstrumentedTest", "destroyDuringObservedLoadingCancelsBeforeOwnerPublication"),
    ("GameWindowFocusInstrumentedTest", "notificationPanelPausesPlayingAndCountdown"),
}
END_CASES = {"normal_end_save_retry", "replay_end_save"}
UI_CASES = {"mono_ui_hit_retry", "cancel_loading"}
CLEANUP = {
    "pause": ("worker_gate_released", "resume_observer_removed", "activities_audio_workers_closed",
              "lifecycle_removed", "calibration_restored", "owned_records_removed", "owned_fixture_removed"),
    "end": ("activities_audio_workers_closed", "lifecycle_removed", "calibration_restored",
            "owned_records_removed", "owned_fixture_removed"),
    "compatibility": ("activities_consumers_joined", "lifecycle_removed", "calibration_restored",
                      "owned_records_removed", "owned_fixtures_removed", "no_new_prepared_directories"),
}
PACKAGE = "cz.garon.pulselane"
UUID = r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
DIRECTORIES = {
    "compatibility": (2, re.compile(r"Game PCM compatibility evidence: (/data/user/0/cz\.garon\.pulselane/cache/game-pcm-compatibility-evidence-" + UUID + r")")),
    "focus": (1, re.compile(r"Lifecycle evidence: (/data/user/0/cz\.garon\.pulselane/cache/lifecycle-evidence-" + UUID + r")")),
}


def lines(text):
    return [line.strip().removeprefix("INSTRUMENTATION_STATUS: stream=") for line in text.splitlines()]


def native_methods_pass(text):
    """Require one start and one success for each exact method, not only OK(6)."""
    started, finished, fields = Counter(), Counter(), {}
    for line in text.splitlines():
        match = re.fullmatch(r"INSTRUMENTATION_STATUS: (class|test)=(.+)", line)
        if match:
            if match[1] in fields:
                return False
            fields[match[1]] = match[2]
        code = re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", line)
        if code:
            number = int(code[1])
            if number not in (0, 1, 2):
                return False
            if number in (0, 1):
                cls = fields.get("class", "")
                if not cls.startswith("cz.garon.pulselane."):
                    return False
                pair = (cls.removeprefix("cz.garon.pulselane."), fields.get("test"))
                if pair not in METHODS:
                    return False
                if number == 1:
                    started[pair] += 1
                else:
                    if started[pair] != 1 or finished[pair]:
                        return False
                    finished[pair] += 1
            fields = {}
    expected = Counter({pair: 1 for pair in METHODS})
    return started == finished == expected and bool(re.search(r"^OK \(6 tests\)$", text, re.M))


def report_pass(report, group, token):
    if not isinstance(report, dict) or report.get("schema_version") != 1 or report.get("owner_token") != token or report.get("status") != "passed" or report.get("error") is not None:
        return False
    cleanup = report.get("cleanup")
    if not isinstance(cleanup, dict) or any(cleanup.get(key) is not True for key in CLEANUP[group]) or any(value is not True for value in cleanup.values()):
        return False
    if group == "pause":
        return all(report.get(key) is True for key in ("preconditions_proven", "paused_note_preserved", "pending_note_preserved", "actual_resumed_hit_proven"))
    if group == "end":
        case = report.get("case")
        return case in END_CASES and report.get("both_input_queues_empty") is True and (
            report.get("retry_record_bytes_unchanged") is True if case == "normal_end_save_retry"
            else report.get("calibrated_replay_successful_completion_and_record") is True)
    case = report.get("case")
    if case == "cancel_loading":
        observation = report.get("cancellation_observation", {})
        return report.get("cancellation_proven") is True and report.get("partial_write_observed") is False and \
            observation.get("mode") == "LOADING" and observation.get("finishing_after_request") is True and \
            all(observation.get(key) is False for key in ("owner_published", "facade_published", "transport_published"))
    return case == "mono_ui_hit_retry" and report.get("ordinary_mono_control", {}).get("compatibility_label_gone") is True and \
        report.get("retry", {}).get("same_owner_and_bytes") is True and report.get("retry", {}).get("new_view_facade_backend_game") is True and \
        report.get("hit", {}).get("judgement") in ("PERFECT_PLUS", "PERFECT", "GREAT") and report.get("hit", {}).get("score", 0) > 0


def export_batch(root, folder, args, text, evidence, lifecycle_validator):
    """Called inside existing APK/log checks and EXIT export, before owned stop."""
    destination = folder / "pcm-app-compatibility"
    destination.mkdir()
    records = evidence["reports"] = []
    clean_lines = lines(text)

    def store(path, data):
        with path.open("xb") as output:
            output.write(data)
        entry = {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        evidence["files"][str(path.relative_to(folder))] = entry
        return entry

    # These existing tests publish final compact JSON but do not both log a guest
    # directory. Preserve the exact JSON substring, not reserialized fields.
    for group, prefix, maximum in (("pause", "Game PCM pause observation: ", 1), ("end", "Game PCM end observation: ", 2)):
        payloads = [line[len(prefix):] for line in clean_lines if line.startswith(prefix)]
        if len(payloads) != maximum:
            evidence["errors"].append(f"{group}: expected {maximum} final JSON records, got {len(payloads)}")
        cases = []
        for index, payload in enumerate(payloads[:maximum]):
            row = {"group": group, "origin": "exact_final_JSON_substring_from_hashed_instrumentation", "index": index, "complete": False}
            records.append(row)
            try:
                data = payload.encode("utf-8")
                if len(data) > 256 * 1024:
                    raise ValueError("Inline report exceeds 256 KiB")
                path = destination / f"{group}-{index}-report.json"
                row["file"] = str(path.relative_to(folder)); store(path, data)
                report = json.loads(data)
                row["case"] = report.get("case", "pending_note_pause")
                row["status"] = report.get("status")
                row["complete"] = report_pass(report, group, args.token)
                cases.append(row["case"])
                if not row["complete"]:
                    raise ValueError("Owner, status, expected case or cleanup/observations incomplete")
            except (ValueError, TypeError, AttributeError, OSError) as error:
                evidence["errors"].append(f"{group}[{index}]: {error}")
        if group == "end" and (len(cases) != 2 or set(cases) != END_CASES):
            evidence["errors"].append("Missing or duplicate end case")

    logged = {group: sorted({match[1] for line in clean_lines if (match := pattern.fullmatch(line))})
              for group, (_, pattern) in DIRECTORIES.items()}
    for group, paths in logged.items():
        if len(paths) != DIRECTORIES[group][0]:
            evidence["errors"].append(f"{group}: unexpected logged directory count {len(paths)}")
    owned = subprocess.run(["bash", str(root / "scripts/emulator.sh"), "owned", "--owner-token", args.token],
                           cwd=root, timeout=15, capture_output=True)
    if owned.returncode:
        raise ValueError("Batch no longer owns emulator; guest export refused")
    adb = Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"
    deadline = time.monotonic() + 90

    def device(*command):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("Batch guest export exceeded 90 seconds")
        return subprocess.run([str(adb), "-s", "emulator-5580", "exec-out", "run-as", PACKAGE, *command],
                              timeout=min(10, remaining), check=True, capture_output=True).stdout

    ui_cases = []
    for group, paths in logged.items():
        # An overfull group is not a pass and reads no extra guest directories.
        for remote in paths[:DIRECTORIES[group][0]]:
            row = {"group": group, "device_directory": remote, "complete": False, "files": {}}
            records.append(row)
            try:
                canonical = device("readlink", "-f", remote).decode().strip()
                if canonical not in (remote, remote.replace("/data/user/0/", "/data/data/", 1)):
                    raise ValueError("Directory resolves outside exact logged UUID")
                row["canonical_device_directory"] = canonical
                local = destination / remote.rsplit("/", 1)[1]; local.mkdir()

                def read(name, budget):
                    path = f"{remote}/{name}"
                    if device("readlink", "-f", path).decode().strip() != f"{canonical}/{name}":
                        raise ValueError("File resolves outside allowlisted path")
                    device("test", "-f", path)
                    size = int(device("stat", "-c", "%s", path).decode().strip())
                    if not 0 < size <= budget:
                        raise ValueError("File exceeds size budget")
                    data = device("head", "-c", str(size + 1), path)
                    if len(data) != size:
                        raise ValueError("File changed while reading")
                    row["files"][name] = store(local / name, data)
                    return data

                report = json.loads(read("report.json", 64 * 1024 if group == "compatibility" else 1024 * 1024))
                row["status"] = report.get("status"); row["case"] = report.get("case", "notification_focus")
                if report.get("owner_token") != args.token:
                    raise ValueError("Report owner mismatch; no PNG access")
                if group == "compatibility":
                    if report.get("evidence_directory") != remote or report.get("case") not in UI_CASES:
                        raise ValueError("Unknown compatibility case/directory")
                    captures = report.get("captures", []); allowed = {"compatibility-mono.png"}
                    ui_cases.append(report["case"])
                else:
                    captures = [p["screenshot"] for p in report.get("phases", []) if isinstance(p, dict) and isinstance(p.get("screenshot"), dict)]
                    allowed = {"playing-panel.png", "countdown-panel.png"}
                if not isinstance(captures, list) or len(captures) > len(allowed) or any(not isinstance(c, dict) or c.get("file") not in allowed for c in captures):
                    raise ValueError("Invalid screenshot declaration")
                names = [c["file"] for c in captures]
                if len(names) != len(set(names)):
                    raise ValueError("Duplicate screenshot declaration")
                for capture in captures:
                    data = read(capture["file"], 8 * 1024 * 1024)
                    if not (len(data) >= 33 and data.startswith(b"\x89PNG\r\n\x1a\n") and data[12:16] == b"IHDR" and data.endswith(b"\x00\x00\x00\x00IEND\xaeB`\x82")):
                        raise ValueError("Incomplete PNG")
                    saved = row["files"][capture["file"]]
                    saved["dimensions"] = list(struct.unpack(">II", data[16:24]))
                    if not all(0 < v <= 8192 for v in saved["dimensions"]) or capture.get("sha256") != saved["sha256"] or [capture.get("width"), capture.get("height")] != saved["dimensions"]:
                        raise ValueError("Capture hash/dimensions mismatch")
                if group == "focus":
                    row["complete"] = lifecycle_validator(report, row["files"], args.token) and all(v is True for v in report.get("cleanup", {}).values())
                else:
                    expected = {"compatibility-mono.png"} if report["case"] == "mono_ui_hit_retry" else set()
                    row["complete"] = report_pass(report, group, args.token) and set(names) == expected and all(
                        c.get("presented_label_verified") is True and [c.get("width"), c.get("height")] == [540, 1200] for c in captures)
                if not row["complete"]:
                    raise ValueError("Report failed/partial or required capture/cleanup absent")
            except (OSError, ValueError, KeyError, TypeError, AttributeError, subprocess.SubprocessError, TimeoutError) as error:
                evidence["errors"].append(f"{group} {remote}: {error}")
    if len(ui_cases) != 2 or set(ui_cases) != UI_CASES:
        evidence["errors"].append("Missing or duplicate compatibility case")
    evidence["native_exact_six_methods_passed"] = native_methods_pass(text)
    evidence["complete_pass_report"] = args.run_exit == 0 and evidence["native_exact_six_methods_passed"] and \
        len(records) == 6 and all(r["complete"] for r in records) and not evidence["errors"]
    if not evidence["complete_pass_report"]:
        evidence["errors"].append("Batch is failed/partial; requires six exact methods and six complete owned reports")
