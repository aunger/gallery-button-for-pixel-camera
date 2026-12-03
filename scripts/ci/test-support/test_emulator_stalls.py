#!/usr/bin/env python3
"""Unit tests for emulator_stalls.py."""

import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, os.path.dirname(__file__))
import emulator_stalls as es

# Recorder-shaped lines; the mock-camera ANR is real (run 39037527808).
MOCK_CAMERA_ANR = (
    "10-17 13:47:41.900   558  5485 E ActivityManager: ANR in com.google.android.GoogleCamera "
    "(com.google.android.GoogleCamera/com.gb4pc.mockcamera.MockCameraActivity)"
)
LAUNCHER_ANR = (
    "10-17 13:46:05.120   558  5100 E ActivityManager: ANR in com.google.android.apps.nexuslauncher"
)
ANR_DETAIL = "10-17 13:46:05.120   558  5100 E ActivityManager: PID: 1234"


def _runner(event: str, method: str, cls: str = "com.gb4pc.ui.MainSettingsScreenTest") -> str:
    level = "E" if event == "failed" else "I"
    return f"10-17 13:46:00.000  4982  4998 {level} TestRunner: {event}: {method}({cls})"


class IsStallProcessTests(unittest.TestCase):
    def test_system_and_launcher_processes_qualify(self):
        for process in (
            "system",
            "com.android.systemui",
            "com.google.android.apps.nexuslauncher",
            "com.android.launcher3",
        ):
            with self.subTest(process=process):
                self.assertTrue(es.is_stall_process(process))

    def test_secondary_process_of_a_qualifying_package_qualifies(self):
        self.assertTrue(es.is_stall_process("com.android.systemui:screenshot"))

    def test_own_packages_do_not_qualify(self):
        for process in (
            "com.gb4pc",
            "com.gb4pc.test",
            "com.gb4pc.mockgallery",
            "com.google.android.GoogleCamera",
        ):
            with self.subTest(process=process):
                self.assertFalse(es.is_stall_process(process))

    def test_other_system_apps_do_not_qualify(self):
        self.assertFalse(es.is_stall_process("com.google.android.gms.persistent"))

    def test_name_sharing_a_prefix_does_not_qualify(self):
        self.assertFalse(es.is_stall_process("com.android.systemuix"))


class FindStallAnrsTests(unittest.TestCase):
    def test_no_anr_means_no_stall(self):
        lines = [_runner("started", "a"), _runner("failed", "a"), _runner("finished", "a")]
        self.assertEqual(es.find_stall_anrs(lines), [])

    def test_mock_camera_anr_alone_is_not_a_stall(self):
        # A focused GB4PC overlay would produce this same record.
        lines = [_runner("started", "a"), MOCK_CAMERA_ANR, _runner("failed", "a")]
        self.assertEqual(es.find_stall_anrs(lines), [])

    def test_qualifying_record_anywhere_in_the_run_is_a_stall(self):
        # Before the first test, during one, between two, and after the last.
        tests = [
            _runner("started", "a"),
            _runner("failed", "a"),
            _runner("finished", "a"),
            _runner("started", "b"),
            _runner("finished", "b"),
        ]
        for at in range(len(tests) + 1):
            lines = [*tests[:at], LAUNCHER_ANR, ANR_DETAIL, *tests[at:]]
            with self.subTest(at=at):
                self.assertEqual(es.find_stall_anrs(lines), [LAUNCHER_ANR])

    def test_returns_every_qualifying_record_in_order(self):
        system = LAUNCHER_ANR.replace("com.google.android.apps.nexuslauncher", "system")
        lines = [f"  {LAUNCHER_ANR}  ", MOCK_CAMERA_ANR, _runner("started", "a"), system]
        self.assertEqual(es.find_stall_anrs(lines), [LAUNCHER_ANR, system])


FIXTURES = Path(__file__).parent / "fixtures" / "emulator_stalls"


class RecordedRunTests(unittest.TestCase):
    """Real CI recordings, saved before their artifacts expired (issues #1334 and #1454)."""

    def _lines(self, name: str) -> list[str]:
        return (FIXTURES / name).read_text(encoding="utf-8").splitlines()

    def test_older_stall_run_as_kept_holds_no_qualifying_anr(self):
        # All seven ANRs are in mock packages, so all six failures stay filed.
        lines = self._lines("run-39037527808-stall.txt")
        self.assertEqual(sum("ActivityManager: ANR in" in line for line in lines), 7)
        self.assertEqual(es.find_stall_anrs(lines), [])

    def test_passing_run_holds_no_qualifying_anr(self):
        self.assertEqual(es.find_stall_anrs(self._lines("run-39273048305-passing.txt")), [])

    def test_stall_run_is_stalled_by_its_three_pixel_launcher_anrs(self):
        # Its six mock-camera ANRs and one mock-gallery ANR do not count.
        lines = self._lines("run-46238747912-stall.txt")
        self.assertEqual(sum("ActivityManager: ANR in" in line for line in lines), 10)
        anrs = es.find_stall_anrs(lines)
        self.assertEqual([record[6:14] for record in anrs], ["07:42:09", "07:42:36", "07:45:19"])
        for record in anrs:
            self.assertIn("ANR in com.google.android.apps.nexuslauncher ", record)


class ReadStallAnrsTests(unittest.TestCase):
    def test_missing_recording_is_no_stall(self):
        self.assertEqual(es.read_stall_anrs(Path("/no/such/recording.txt")), [])

    def test_reads_a_recording_file(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "stall-logcat.txt"
            path.write_text(
                "\n".join(["--------- beginning of system", LAUNCHER_ANR, _runner("started", "a")])
                + "\n",
                encoding="utf-8",
            )
            anrs = es.read_stall_anrs(path)
        self.assertEqual(anrs, [LAUNCHER_ANR])


if __name__ == "__main__":
    unittest.main()
