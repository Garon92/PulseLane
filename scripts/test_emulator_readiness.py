"""Readiness regression tests. No emulator, adb process or real sleep is used."""
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


SPEC = importlib.util.spec_from_file_location("emulator_guard", Path(__file__).with_name("emulator-compact-check.py"))
guard = importlib.util.module_from_spec(SPEC)
with patch.dict(os.environ, {"ANDROID_HOME": "/unused-sdk", "ANDROID_AVD_HOME": "/unused-avd"}):
    SPEC.loader.exec_module(guard)


class Clock:
    now = 0.0

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


class ReadinessTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = Path(self.folder.name)
        self.clock = Clock()
        self.record = {"token": "a" * 32, "pid": 123, "started": "original",
                       "registered_monotonic": 0, "profile": "compact", "boot_timeout_seconds": 180}
        self.output = self.root / "emulator-runs" / self.record["token"]
        self.output.mkdir(parents=True)
        (self.root / "hardware-qemu.ini").write_text("hw.lcd.width=540\nhw.lcd.height=1200\n"
            "hw.lcd.density=210\nhw.cpu.ncore=2\nhw.ramSize=2560\n")
        self.replies = {("getprop", "sys.boot_completed"): "1", ("wm", "size"): "Physical size: 540x1200",
            ("wm", "density"): "Physical density: 210", ("cat", "/proc/meminfo"): "MemTotal: 2400000 kB",
            ("cat", "/sys/devices/system/cpu/present"): "0-1", ("cat", "/proc/pressure/cpu"): "some avg10=0.00",
            ("-d", "-t", "200"): "bounded boot log"}
        self.calls = []
        for target, value in (("LOCAL", self.root), ("AVD", self.root), ("time", self.clock)):
            mock = patch.object(guard, target, value)
            mock.start()
            self.addCleanup(mock.stop)
        self.ownership = patch.object(guard, "matches", return_value=True).start()
        self.addCleanup(patch.stopall)
        patch.object(guard, "adb", side_effect=self.adb).start()
        patch.object(guard, "run", return_value="123 4 10").start()

    def adb(self, *args, timeout):
        self.assertGreater(timeout, 0)
        self.assertLessEqual(self.clock.now + timeout, 180)
        self.calls.append((args, timeout))
        reply = self.replies[args[1:]]
        if isinstance(reply, list):
            reply = reply.pop(0)
        if isinstance(reply, BaseException):
            self.clock.now += timeout
            raise reply
        return reply

    def evidence(self):
        return json.loads((self.output / "readiness.json").read_text())

    def test_window_manager_timeout_then_readiness_without_restarting_deadline(self):
        self.replies[("wm", "size")] = [subprocess.TimeoutExpired("wm size", 8), "Physical size: 540x1200"]
        self.assertEqual(guard.wait_ready(self.record), 0)
        self.assertEqual(self.clock.now, 9)
        self.assertEqual(self.evidence()["status"], "ready")
        self.assertEqual([timeout for args, timeout in self.calls if args == ("shell", "wm", "size")], [8, 8])
        self.assertTrue(all(call.args[1] == 180 for call in self.ownership.call_args_list))
        boot = json.loads((self.output / "boot.json").read_text())
        self.assertEqual(boot["boot_seconds_since_ready_wait"], 0)

    def test_boot_and_service_queries_share_one_total_budget(self):
        real_adb = self.adb

        def late_boot(*args, timeout):
            if args == ("shell", "getprop", "sys.boot_completed"):
                self.clock.now += timeout
                return "1" if self.clock.now >= 174 else "0"
            return real_adb(*args, timeout=timeout)

        self.replies[("wm", "size")] = subprocess.TimeoutExpired("wm size", 8)
        with patch.object(guard, "adb", side_effect=late_boot):
            with self.assertRaisesRegex(TimeoutError, "deadline expired"):
                guard.wait_ready(self.record)
        self.assertEqual(self.clock.now, 180)
        self.assertEqual(self.calls, [(("logcat", "-d", "-t", "200"), 2), (("shell", "wm", "size"), 4)])
        self.assertEqual(self.evidence()["status"], "failed")

    def test_early_log_is_one_bounded_excerpt_after_threshold(self):
        readiness = guard.Readiness(self.record, 180)
        self.replies[("-d", "-t", "200")] = "č" * 50000
        self.clock.now = 119
        readiness.early_boot_log()
        self.assertEqual(self.calls, [])
        self.clock.now = 120
        readiness.early_boot_log()
        self.clock.now = 140
        readiness.early_boot_log()
        self.assertEqual(self.calls, [(("logcat", "-d", "-t", "200"), 2)])
        raw = (self.output / "boot-log-early.txt").read_bytes()
        self.assertEqual(len(raw), 65536)
        self.assertEqual(raw.decode("utf-8"), "č" * 32768)
        self.assertTrue(self.evidence()["early_boot_log"]["truncated"])

    def test_early_log_timeout_uses_remaining_budget_and_is_not_retried(self):
        readiness = guard.Readiness(self.record, 180)
        self.clock.now = 179
        self.replies[("-d", "-t", "200")] = subprocess.TimeoutExpired("logcat", 1)
        readiness.early_boot_log()
        readiness.early_boot_log()
        self.assertEqual(self.clock.now, 180)
        self.assertEqual(self.calls, [(("logcat", "-d", "-t", "200"), 1)])
        self.assertEqual(self.evidence()["early_boot_log"]["status"], "unavailable")
        with self.assertRaises(TimeoutError):
            readiness.remaining(1)

    def test_fast_boot_records_property_without_early_log(self):
        self.assertEqual(guard.wait_ready(self.record), 0)
        evidence = self.evidence()
        self.assertNotIn("early_boot_log", evidence)
        self.assertEqual(evidence["attempts"][0]["boot_property"], "1")
        self.assertFalse(evidence["attempts"][0]["boot_property_truncated"])
        self.assertTrue(all("owner_before_seconds" in a and "owner_after_seconds" in a for a in evidence["attempts"]))

    def test_ownership_loss_after_probe_prevents_retry(self):
        self.ownership.side_effect = [True, True, True, False]
        self.replies[("wm", "size")] = subprocess.TimeoutExpired("wm size", 8)
        with self.assertRaisesRegex(RuntimeError, "ownership changed"):
            guard.wait_ready(self.record)
        self.assertEqual(len(self.calls), 2)  # boot flag, then one wm probe
        self.assertEqual(self.evidence()["status"], "failed")

    def test_wrong_geometry_or_resource_budget_is_not_retried(self):
        for key, invalid, expected in ((("wm", "size"), "Physical size: 1080x2400", "framebuffer"),
                (("wm", "density"), "Physical density: 420", "density"),
                (("cat", "/sys/devices/system/cpu/present"), "0-3", "CPU budget"),
                (("cat", "/proc/meminfo"), "MemTotal: 3000000 kB", "2560MB")):
            with self.subTest(key=key):
                previous = self.replies[key]
                self.replies[key] = invalid
                self.calls.clear()
                with self.assertRaisesRegex(RuntimeError, expected):
                    guard.wait_ready(self.record)
                self.assertEqual(sum(args[1:] == key for args, _ in self.calls), 1)
                self.assertFalse(any("reset" in args for args, _ in self.calls))
                self.replies[key] = previous

    def test_known_override_reset_is_never_retried_after_timeout(self):
        self.replies[("wm", "size")] += "\nOverride size: 1600x720"
        self.replies[("wm", "size", "reset")] = subprocess.TimeoutExpired("wm size reset", 8)
        with self.assertRaises(subprocess.TimeoutExpired):
            guard.wait_ready(self.record)
        self.assertEqual(sum(args == ("shell", "wm", "size", "reset") for args, _ in self.calls), 1)
        self.assertFalse(any(args == ("shell", "wm", "density", "reset") for args, _ in self.calls))
        self.assertEqual(self.evidence()["status"], "failed")

    def test_retry_api_refuses_mutating_command(self):
        readiness = guard.Readiness(self.record, 180)
        with self.assertRaisesRegex(ValueError, "read-only"):
            readiness.command("shell", "wm", "size", "reset", retry_read=True)
        self.assertEqual(self.calls, [])

    def test_transient_service_error_is_retried_but_missing_adb_is_not(self):
        self.replies[("wm", "size")] = [subprocess.CalledProcessError(1, "wm size"), "Physical size: 540x1200"]
        self.assertEqual(guard.wait_ready(self.record), 0)
        self.calls.clear()
        self.replies[("wm", "size")] = FileNotFoundError("adb missing")
        with self.assertRaises(FileNotFoundError):
            guard.wait_ready(self.record)
        self.assertEqual(len(self.calls), 2)
        self.assertEqual(self.evidence()["status"], "failed")


if __name__ == "__main__":
    unittest.main()
