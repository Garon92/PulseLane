#!/usr/bin/env python3
"""Scoped ownership, bounded boot checks and compact INI restoration for emulator.sh."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parent.parent
LOCAL = ROOT / ".local"
SDK = Path(os.environ["ANDROID_HOME"])
AVD = Path(os.environ["ANDROID_AVD_HOME"]) / "pulselane_api35.avd"
OWNER = LOCAL / "emulator-owner.json"
INI = ("config.ini", "hardware-qemu.ini", "emulator-user.ini")


def run(*args, timeout=5):
    return subprocess.run(args, capture_output=True, text=True, timeout=timeout, check=True).stdout.strip()


def adb(*args, timeout=5):
    return run(str(SDK / "platform-tools/adb"), "-s", "emulator-5580", *args, timeout=timeout)


def info(pid, deadline=None):
    def budget():
        remaining = 5 if deadline is None else deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("Process inspection deadline expired")
        return min(5, remaining)
    try:
        command = run("ps", "-p", str(pid), "-o", "command=", timeout=budget())
        started = run("ps", "-p", str(pid), "-o", "lstart=", timeout=budget())
        status = run("ps", "-p", str(pid), "-o", "stat=", timeout=budget())
        return None if status.startswith("Z") else {"pid": pid, "command": command, "started": started}
    except subprocess.CalledProcessError:
        return None


def matches(record, deadline=None):
    current = info(record["pid"], deadline)
    if not current or current["started"] != record["started"]:
        return False
    line = current["command"]
    patterns = (r"(?:^|\s)-avd\s+pulselane_api35(?:\s|$)", r"(?:^|\s)-port\s+5580(?:\s|$)",
                r"(?:^|\s)-no-window(?:\s|$)", r"(?:^|\s)-no-audio(?:\s|$)")
    compact = bool(re.search(r"-lcd-scaling-factor\s+0\.5(?:\s|$)", line)) and \
        bool(re.search(r"(?:^|\s)-skin\s+540x1200(?:\s|$)", line))
    return str(SDK / "emulator") + "/" in line and all(re.search(p, line) for p in patterns) and \
        (compact if record["profile"] == "compact" else "-lcd-scaling-factor" not in line)


def save(path, value):
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, indent=2) + "\n")
    temporary.replace(path)


def ini(path):
    return {k.strip(): v.strip() for k, v in (line.split("=", 1) for line in path.read_text().splitlines() if "=" in line)}


def directory(token):
    if not re.fullmatch(r"[a-f0-9]{32}", token or ""):
        raise ValueError("Invalid run token")
    return LOCAL / "emulator-runs" / token


def backup(token):
    folder = directory(token)
    config = ini(AVD / "config.ini")
    if [config.get(k) for k in ("hw.lcd.width", "hw.lcd.height", "hw.lcd.density")] != ["1080", "2400", "420"]:
        raise RuntimeError("Compact requires original 1080x2400 / 420dpi config")
    manifest = {}
    for name in INI:
        source = AVD / name
        if source.is_symlink():
            raise RuntimeError("Unexpected AVD INI symlink")
        manifest[name] = None
        if source.exists():
            shutil.copy2(source, folder / name)
            manifest[name] = hashlib.sha256(source.read_bytes()).hexdigest()
    save(folder / "backup.json", manifest)


def restore(record):
    folder = directory(record["token"])
    listing = run("ps", "-axo", "command=")
    if any(str(SDK / "emulator") + "/" in line and "-avd pulselane_api35" in line for line in listing.splitlines()):
        raise RuntimeError("An AVD process remains; refusing INI restoration")
    manifest = json.loads((folder / "backup.json").read_text())
    for name in INI:
        target = AVD / name
        if target.is_symlink():
            raise RuntimeError("Unexpected INI symlink; backup retained")
        if target.exists():
            shutil.copy2(target, folder / (name + ".after"))
        if manifest[name] is None:
            target.unlink(missing_ok=True)
        else:
            original = folder / name
            if hashlib.sha256(original.read_bytes()).hexdigest() != manifest[name]:
                raise RuntimeError("Backup hash mismatch")
            temporary = AVD / (name + ".pulselane-restore")
            shutil.copy2(original, temporary)
            temporary.replace(target)
            if hashlib.sha256(target.read_bytes()).hexdigest() != manifest[name]:
                raise RuntimeError("INI restoration hash mismatch")
    save(folder / "restored.json", {"restored": True})


def stop(record, bootstrap=False):
    folder = directory(record["token"])
    history_file = folder / "shutdown.json"
    history = json.loads(history_file.read_text()) if history_file.exists() else {"attempts": []}
    evidence = {"started_monotonic": time.monotonic(), "started_wall_time": time.time(),
                "method": "pending", "closed": False, "guest": {"attempted": False}, "signals": []}
    history["attempts"].append(evidence)

    def checkpoint():
        save(history_file, history)

    def may_stop(deadline=None):
        current = info(record["pid"], deadline)
        if not current or current["started"] != record["started"]:
            return False
        if bootstrap:
            return run("ps", "-p", str(record["pid"]), "-o", "ppid=") == str(os.getppid())
        return matches(record, deadline)

    def alive(deadline=None):
        current = info(record["pid"], deadline)
        if current and current["started"] != record["started"]:
            raise RuntimeError("PID identity changed during shutdown; refusing further actions")
        return current is not None

    def wait_exit(deadline):
        while time.monotonic() < deadline:
            try:
                if not alive(deadline):
                    return True
            except (TimeoutError, subprocess.TimeoutExpired):
                # A process-inspection timeout is not evidence of exit. Return
                # to the caller so the independently verified fallback can run.
                # Identity errors deliberately propagate and prohibit signals.
                return False
            time.sleep(min(.25, max(0, deadline - time.monotonic())))
        return False

    def guest_shutdown():
        guest = evidence["guest"]
        guest["started_monotonic"] = time.monotonic()
        guest["budget_seconds"] = 20
        deadline = time.monotonic() + 20

        def budget(maximum=2):
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("Guest shutdown budget expired")
            return min(maximum, remaining)

        def bound_ports():
            if not may_stop(deadline):
                raise RuntimeError("Process identity changed before guest command")
            lsof = shutil.which("lsof")
            if not lsof:
                raise RuntimeError("lsof unavailable; cannot bind serial ports to the owned PID")
            for port in (5580, 5581):
                listeners = run(lsof, "-nP", "-a", "-p", str(record["pid"]),
                                f"-iTCP:{port}", "-sTCP:LISTEN", "-t", timeout=budget())
                if set(listeners.split()) != {str(record["pid"])}:
                    raise RuntimeError(f"Port {port} is not bound to the owned PID")

        try:
            bound_ports()
            # Public adb exposes transport IDs in the long device listing. Keep
            # only the exact owned serial; never log or act on other rows.
            listing = run(str(SDK / "platform-tools/adb"), "devices", "-l", timeout=budget())
            owned_rows = [fields for line in listing.splitlines()
                          if (fields := line.split()) and fields[0] == "emulator-5580"]
            if len(owned_rows) != 1 or len(owned_rows[0]) < 3 or owned_rows[0][1] != "device":
                raise RuntimeError("Expected exactly one online emulator-5580 device row")
            transport_fields = [field for field in owned_rows[0][2:] if field.startswith("transport_id:")]
            if len(transport_fields) != 1 or not re.fullmatch(r"transport_id:[1-9][0-9]*", transport_fields[0]):
                raise RuntimeError("Missing, duplicate or invalid owned emulator transport ID")
            transport = transport_fields[0].split(":", 1)[1]
            guest.update(device_row=" ".join(owned_rows[0])[:2048], transport_id=transport,
                         transport_source="adb devices -l exact serial")
            pinned = [str(SDK / "platform-tools/adb"), "-t", transport]
            if run(*pinned, "get-state", timeout=budget()) != "device":
                raise RuntimeError("Owned guest is not online")
            avd_name = run(*pinned, "emu", "avd", "name", timeout=budget()).splitlines()
            if avd_name not in (["pulselane_api35"], ["pulselane_api35", "OK"]):
                raise RuntimeError("Pinned transport has a different AVD name")
            if run(*pinned, "shell", "getprop", "sys.boot_completed", timeout=budget()) != "1":
                raise RuntimeError("Guest boot is incomplete; use PID-only fallback")
            # Recheck identity and both port bindings immediately before the only
            # guest mutation. The pinned transport cannot retarget a reused serial.
            bound_ports()
            command_budget = budget(8)
            guest.update(attempted=True, avd_name="pulselane_api35",
                         request_monotonic=time.monotonic())
            checkpoint()
            try:
                result = subprocess.run(pinned + ["shell", "svc", "power", "shutdown"],
                                        timeout=command_budget, capture_output=True, text=True)
                guest.update(command_returncode=result.returncode, stdout=result.stdout[-2048:], stderr=result.stderr[-2048:])
            except subprocess.TimeoutExpired:
                # Killing the adb client does not cancel a request already delivered.
                guest["command_timed_out"] = True
            guest["command_finished_monotonic"] = time.monotonic()
            checkpoint()
            guest["process_exit_observed"] = wait_exit(deadline)
        except (subprocess.SubprocessError, OSError, RuntimeError, TimeoutError) as error:
            guest["error"] = f"{type(error).__name__}: {error}"
            if isinstance(error, subprocess.CalledProcessError):
                is_listing = list(error.cmd) == [str(SDK / "platform-tools/adb"), "devices", "-l"]

                def bounded_output(value):
                    value = value or ""
                    if is_listing:
                        value = "\n".join(line for line in value.splitlines()
                                          if line.split() and line.split()[0] == "emulator-5580")
                    return value[-2048:]

                guest["command_failure"] = {
                    "returncode": error.returncode,
                    "stdout": bounded_output(error.stdout), "stderr": bounded_output(error.stderr),
                    "output_scope": "exact_owned_device_rows" if is_listing else "bounded_command_output",
                }
        guest["finished_monotonic"] = time.monotonic()
        checkpoint()
        return guest["attempted"] and guest.get("process_exit_observed", False)

    checkpoint()
    try:
        if alive():
            if not may_stop():
                raise RuntimeError("PID/start time/profile mismatch; refusing stop or restore")
            if bootstrap:
                evidence["guest"]["skipped_reason"] = "Unregistered bootstrap child; no serial commands permitted"
            elif guest_shutdown():
                evidence["method"] = "guest_request_then_process_exit"
                evidence["confirmation"] = "Owned process exited after guest request without any host signal; command exit alone is not confirmation"
            if alive():
                # Fallback still targets only the verified PID, never an adb serial.
                for sig, seconds in ((signal.SIGTERM, 25), (signal.SIGKILL, 5)):
                    if not alive():
                        break
                    if not may_stop():
                        if not alive():
                            break
                        raise RuntimeError("Process identity changed before fallback signal")
                    event = {"signal": sig.name, "sent_monotonic": time.monotonic(), "wait_seconds": seconds}
                    try:
                        os.kill(record["pid"], sig)
                    except ProcessLookupError:
                        if not alive():
                            break
                        raise
                    evidence["method"] = "sigterm_fallback" if sig == signal.SIGTERM else "sigkill_fallback"
                    evidence["signals"].append(event)
                    checkpoint()
                    event["process_exit_observed"] = wait_exit(time.monotonic() + seconds)
                    event["wait_finished_monotonic"] = time.monotonic()
                    checkpoint()
                    if event["process_exit_observed"]:
                        break
            if evidence["method"] == "pending":
                evidence["method"] = "guest_request_then_process_exit" if evidence["guest"]["attempted"] else "exited_during_preflight"
                if evidence["guest"]["attempted"]:
                    evidence["confirmation"] = "Owned process exit observed after guest wait budget; no host signal was sent"
        else:
            evidence["method"] = "already_exited"
        if alive():
            raise RuntimeError("Owned AVD did not exit; restoration deferred")
        evidence["process_exit_observed_monotonic"] = time.monotonic()
        checkpoint()
        if record["profile"] == "compact":
            restore(record)
        evidence.update(closed=True, finished_monotonic=time.monotonic(), finished_wall_time=time.time())
        checkpoint()
        save(folder / "closed.json", evidence)
    except Exception as error:
        evidence.update(error=f"{type(error).__name__}: {error}", finished_monotonic=time.monotonic())
        checkpoint()
        raise
    if OWNER.exists() and json.loads(OWNER.read_text())["token"] == record["token"]:
        OWNER.unlink()
    pid_file = LOCAL / "emulator.pid"
    if pid_file.exists() and pid_file.read_text().strip() == str(record["pid"]):
        pid_file.unlink()


class Readiness:
    """One deadline for boot and required guest services; never retry mutations."""

    READ_ONLY = {("shell", "wm", "size"), ("shell", "wm", "density"),
                 ("shell", "cat", "/proc/meminfo"),
                 ("shell", "cat", "/sys/devices/system/cpu/present")}

    def __init__(self, record, budget):
        self.record = record
        self.started = time.monotonic()
        self.deadline = self.started + budget
        self.evidence = {"budget_seconds": budget, "status": "waiting", "attempts": []}

    def checkpoint(self):
        save(directory(self.record["token"]) / "readiness.json", self.evidence)

    def remaining(self, maximum):
        remaining = self.deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("Emulator readiness deadline expired")
        return min(maximum, remaining)

    def owned(self):
        started = time.monotonic()
        self.remaining(1)
        # The launcher replaces itself with the emulator proper, and on a busy host ps shows neither command line for a
        # moment. The same process (same start) gets two seconds to match again; any other is refused at once.
        while not matches(self.record, self.deadline):
            current = info(self.record["pid"], self.deadline)
            if not current or current["started"] != self.record["started"] or time.monotonic() - started > 2:
                raise RuntimeError("Emulator exited or ownership changed while booting")
            time.sleep(self.remaining(.1))
        self.remaining(1)
        return time.monotonic() - started

    def command(self, *args, maximum=8, retry_read=False):
        if retry_read and args not in self.READ_ONLY:
            raise ValueError("Only required read-only readiness probes may be retried")
        while True:
            owner_seconds = self.owned()
            attempt = {"command": list(args), "started_seconds": time.monotonic() - self.started,
                       "owner_before_seconds": owner_seconds}
            error = None
            try:
                result = adb(*args, timeout=self.remaining(maximum))
                attempt["status"] = "returned"
                if args == ("shell", "getprop", "sys.boot_completed"):
                    attempt.update(boot_property=result[:64], boot_property_truncated=len(result) > 64)
            except subprocess.SubprocessError as caught:
                error = caught
                attempt.update(status="command_error", error=str(caught)[:512])
            except OSError as caught:
                attempt.update(status="local_error", error=str(caught)[:512])
                raise
            finally:
                attempt["finished_seconds"] = time.monotonic() - self.started
                self.evidence["attempts"].append(attempt)
                self.checkpoint()
            # A successful adb reply is not sufficient if the owned process died
            # or changed during the command. This check shares the same deadline.
            attempt["owner_after_seconds"] = self.owned()
            if error is None:
                return result
            if not retry_read:
                raise error
            time.sleep(min(1, self.remaining(1)))

    def early_boot_log(self):
        """One optional excerpt after 120s; consumes the original readiness budget."""
        if "early_boot_log" in self.evidence or time.monotonic() - self.started < 120:
            return
        note = {"attempted": True, "maximum_seconds": 2, "maximum_bytes": 65536,
                "started_seconds": time.monotonic() - self.started}
        self.evidence["early_boot_log"] = note  # Never retry even if the command fails.
        self.checkpoint()
        try:
            result = self.command("logcat", "-d", "-t", "200", maximum=2)
            raw = result.encode("utf-8")
            excerpt = raw[:65536].decode("utf-8", errors="ignore").encode("utf-8")
            path = directory(self.record["token"]) / "boot-log-early.txt"
            path.write_bytes(excerpt)
            note.update(status="captured", file=path.name, bytes=len(excerpt), truncated=len(raw) > 65536)
        except (subprocess.SubprocessError, OSError) as error:
            note.update(status="unavailable", error=str(error)[:512])
        finally:
            note["finished_seconds"] = time.monotonic() - self.started
            self.checkpoint()


def verify_compact(record, readiness):
    observed = {}
    for key, args in (("size", ("wm", "size")), ("density", ("wm", "density")),
                      ("memory", ("cat", "/proc/meminfo")), ("cpus", ("cat", "/sys/devices/system/cpu/present"))):
        observed[key] = readiness.command("shell", *args, retry_read=True)
    # PSI is optional diagnostics: some Android images deny shell access or omit it.
    # Geometry and CPU/RAM ownership limits remain mandatory below.
    try:
        observed["pressure"] = readiness.command("shell", "cat", "/proc/pressure/cpu", maximum=3)
    except (subprocess.SubprocessError, OSError) as error:
        observed["pressure"] = {"available": False, "error": str(error),
                                "stderr": getattr(error, "stderr", None)}
    hardware = ini(AVD / "hardware-qemu.ini")
    observed["hardware"] = {k: hardware.get(k) for k in ("hw.lcd.width", "hw.lcd.height", "hw.lcd.density", "hw.cpu.ncore", "hw.ramSize")}
    observed["requested_memory_mb"] = 2048
    save(directory(record["token"]) / "compact-observed.json", observed)
    # The old project screenshot test left this exact landscape override behind.
    # Resetting it in a separate boot did not survive shutdown. Repair it in the
    # same owned compact run, record the previous values, then enforce all guards.
    size_override = re.search(r"^Override size:\s*(\S+)\s*$", observed["size"], re.M)
    density_override = re.search(r"^Override density:\s*(\S+)\s*$", observed["density"], re.M)
    if (size_override or density_override) and \
            (not size_override or size_override[1] == "1600x720") and \
            (not density_override or density_override[1] == "320") and \
            re.search(r"^Physical size:\s*540x1200\s*$", observed["size"], re.M) and \
            re.search(r"^Physical density:\s*210\s*$", observed["density"], re.M):
        observed["previous_known_test_overrides"] = {"size": observed["size"], "density": observed["density"]}
        save(directory(record["token"]) / "compact-observed.json", observed)
        readiness.command("shell", "wm", "size", "reset")
        readiness.command("shell", "wm", "density", "reset")
        readiness.command("shell", "sync")
        observed["size"] = readiness.command("shell", "wm", "size", retry_read=True)
        observed["density"] = readiness.command("shell", "wm", "density", retry_read=True)
        observed["cleared_known_test_overrides"] = True
        save(directory(record["token"]) / "compact-observed.json", observed)
    if not re.search(r"^Physical size:\s*540x1200\s*$", observed["size"], re.M) or "Override" in observed["size"]:
        raise RuntimeError("Physical framebuffer must be 540x1200 without a saved wm override")
    if not re.search(r"^Physical density:\s*210\s*$", observed["density"], re.M) or "Override" in observed["density"]:
        raise RuntimeError("Physical density must be 210 without a saved wm override")
    if hardware.get("hw.cpu.ncore") != "2" or observed["cpus"] != "0-1":
        raise RuntimeError("Guest CPU budget changed")
    memory = int(hardware.get("hw.ramSize", "0"))
    guest = re.search(r"^MemTotal:\s*(\d+)\s+kB", observed["memory"], re.M)
    if not 0 < memory <= 2560 or not guest or not 0 < int(guest[1]) <= 2560 * 1024:
        raise RuntimeError("Guest exceeds previous effective 2560MB budget")
    print(f"Compact geometry verified; requested 2048MB / effective {memory}MB, 2 CPUs.")


def diagnose(record):
    folder = directory(record["token"])
    data = {"boot_timeout_seconds": record.get("boot_timeout_seconds", 180),
            "elapsed_since_registration_seconds": time.monotonic() - record.get("registered_monotonic", time.monotonic()),
            "owned_process_confirmed": matches(record)}
    probes = [("host_pid_priority", lambda: run("ps", "-p", str(record["pid"]), "-o", "pid=,pri=,ni=,%cpu=,rss=,stat=", timeout=3))]
    if data["owned_process_confirmed"]:
        probes += [("logcat", lambda: adb("logcat", "-d", "-t", "1000", timeout=4)),
                   ("guest_cpu_pressure", lambda: adb("shell", "cat", "/proc/pressure/cpu", timeout=3)),
                   ("guest_memory", lambda: adb("shell", "cat", "/proc/meminfo", timeout=3))]
    for name, probe in probes:
        try:
            data[name] = probe()
        except (subprocess.SubprocessError, OSError) as error:
            data[name] = {"error": str(error)}
    hardware = AVD / "hardware-qemu.ini"
    if hardware.is_file():
        shutil.copy2(hardware, folder / "hardware-qemu.ini.failure")
    save(folder / "failure-diagnostics.json", data)


def boot_timeout(value):
    if not re.fullmatch(r"[1-6][0-9]{2}", value) or not 180 <= int(value) <= 600:
        raise argparse.ArgumentTypeError("Boot timeout must be an integer from 180 to 600 seconds")
    return int(value)


def wait_ready(record):
    budget = record.get("boot_timeout_seconds", 180)
    if type(budget) is not int or not 180 <= budget <= 600:
        raise ValueError("Malformed boot budget; refusing readiness wait")
    readiness = Readiness(record, budget)
    try:
        while True:
            boot_value = None
            try:
                boot_value = readiness.command("shell", "getprop", "sys.boot_completed", maximum=2)
            except subprocess.SubprocessError:
                pass
            if boot_value == "1":
                boot = {"boot_timeout_seconds": budget,
                        "boot_seconds_since_ready_wait": time.monotonic() - readiness.started,
                        "seconds_since_registration": time.monotonic() - record["registered_monotonic"]}
                save(directory(record["token"]) / "boot.json", boot)
                if record["profile"] == "compact":
                    verify_compact(record, readiness)
                readiness.owned()
                readiness.evidence["status"] = "ready"
                # Optional host diagnostics also consume only the original budget.
                try:
                    boot["host_pid_priority"] = run("ps", "-p", str(record["pid"]), "-o",
                        "pid=,pri=,ni=,%cpu=,rss=,stat=", timeout=readiness.remaining(3))
                except (subprocess.SubprocessError, OSError) as error:
                    boot["host_pid_priority"] = {"error": str(error)}
                save(directory(record["token"]) / "boot.json", boot)
                readiness.owned()
                return 0
            if boot_value is not None:
                readiness.early_boot_log()
            time.sleep(min(1, readiness.remaining(1)))
    except Exception as error:
        readiness.evidence.update(status="failed", error=f"{type(error).__name__}: {error}")
        raise
    finally:
        readiness.evidence["elapsed_seconds"] = time.monotonic() - readiness.started
        readiness.checkpoint()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("backup", "register", "abort", "owned", "ready", "diagnose", "stop"))
    parser.add_argument("--token")
    parser.add_argument("--pid", type=int)
    parser.add_argument("--profile", choices=("standard", "compact"))
    parser.add_argument("--boot-timeout", type=boot_timeout)
    args = parser.parse_args()
    if args.boot_timeout is not None and args.action != "register":
        parser.error("--boot-timeout applies only to register; ready uses the owner's recorded budget")
    if args.token:
        directory(args.token)
    if args.action == "backup":
        backup(args.token)
        return 0
    if args.action == "abort":
        if not args.pid or args.pid <= 1 or not args.profile:
            raise ValueError("Aborting an unregistered child requires PID and profile")
        current = info(args.pid)
        record = {"pid": args.pid, "started": current["started"] if current else "", "token": args.token, "profile": args.profile}
        stop(record, bootstrap=True)
        return 0
    if args.action == "register":
        current = info(args.pid)
        if not current:
            raise RuntimeError("New emulator already exited")
        record = {**current, "token": args.token, "profile": args.profile, "registered_monotonic": time.monotonic(),
                  "boot_timeout_seconds": args.boot_timeout if args.boot_timeout is not None else 180}
        if not matches(record):
            raise RuntimeError("New process does not have the required silent flags")
        save(OWNER, record)
        save(directory(args.token) / "owner.json", record)
        return 0
    record = json.loads(OWNER.read_text()) if OWNER.exists() else None
    if not record or args.token and record["token"] != args.token:
        return 1 if args.action in ("owned", "ready") else 0
    directory(record["token"])
    if record.get("profile") not in ("standard", "compact") or not isinstance(record.get("pid"), int) or record["pid"] <= 1 or not record.get("started"):
        raise ValueError("Malformed owner record; refusing lifecycle action")
    if args.action == "owned":
        return 0 if matches(record) else 1
    if args.action == "stop":
        stop(record)
        return 0
    if args.action == "diagnose":
        diagnose(record)
        return 0
    return wait_ready(record)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (Exception, KeyboardInterrupt) as error:
        print(f"Emulator guard: {error}", file=sys.stderr)
        sys.exit(1)
