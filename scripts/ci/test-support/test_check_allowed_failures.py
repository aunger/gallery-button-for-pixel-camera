#!/usr/bin/env python3
"""Unit tests for check_allowed_failures.py."""

import io
import os
import sys
import tempfile
import textwrap
import unittest
from contextlib import redirect_stdout
from pathlib import Path

sys.path.insert(0, os.path.dirname(__file__))
import check_allowed_failures as caf

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------


def _write(directory: Path, filename: str, content: str) -> Path:
    path = directory / filename
    path.write_text(textwrap.dedent(content), encoding="utf-8")
    return path


PASSING_XML = """\
    <?xml version="1.0" encoding="UTF-8"?>
    <testsuite name="com.example.FooTest" tests="2" failures="0" errors="0">
      <testcase name="testA" classname="com.example.FooTest"/>
      <testcase name="testB" classname="com.example.FooTest"/>
    </testsuite>
"""

FAILING_XML = """\
    <?xml version="1.0" encoding="UTF-8"?>
    <testsuite name="com.example.BarTest" tests="2" failures="1" errors="0">
      <testcase name="testC" classname="com.example.BarTest"/>
      <testcase name="testD" classname="com.example.BarTest">
        <failure message="AssertionError">Expected true but was false</failure>
      </testcase>
    </testsuite>
"""

ERROR_XML = """\
    <?xml version="1.0" encoding="UTF-8"?>
    <testsuite name="com.example.BazTest" tests="1" failures="0" errors="1">
      <testcase name="testE" classname="com.example.BazTest">
        <error message="NullPointerException">NPE</error>
      </testcase>
    </testsuite>
"""

SKIPPED_XML = """\
    <?xml version="1.0" encoding="UTF-8"?>
    <testsuite name="com.example.SkipTest" tests="1" failures="0" errors="0" skipped="1">
      <testcase name="testF" classname="com.example.SkipTest">
        <skipped/>
      </testcase>
    </testsuite>
"""


# ---------------------------------------------------------------------------
# Allowlist loading
# ---------------------------------------------------------------------------


class LoadAllowlistTests(unittest.TestCase):
    def test_missing_file_returns_empty_set(self):
        self.assertEqual(caf.load_allowlist(None), set())
        self.assertEqual(caf.load_allowlist(Path("/no/such/file.txt")), set())

    def test_parses_entries_and_strips_comments(self):
        with tempfile.TemporaryDirectory() as d:
            path = _write(
                Path(d),
                "allow.txt",
                """\
                # a header comment
                com.example.BarTest#testD

                com.example.FooTest      # inline comment
                  com.example.BazTest#testE
            """,
            )
            self.assertEqual(
                caf.load_allowlist(path),
                {
                    "com.example.BarTest#testD",
                    "com.example.FooTest",
                    "com.example.BazTest#testE",
                },
            )

    def test_method_separator_hash_is_not_treated_as_comment(self):
        # The `#` separating class from method must survive, even when the line
        # also carries a whitespace-preceded inline comment.
        with tempfile.TemporaryDirectory() as d:
            path = _write(
                Path(d),
                "allow.txt",
                """\
                com.example.BarTest#testD   # flaky, see #123
            """,
            )
            self.assertEqual(
                caf.load_allowlist(path),
                {"com.example.BarTest#testD"},
            )


class IsAllowedTests(unittest.TestCase):
    def test_method_level_match(self):
        f = caf.FailedTest("com.example.BarTest", "testD", "Unit Tests")
        self.assertTrue(caf.is_allowed(f, {"com.example.BarTest#testD"}))
        self.assertFalse(caf.is_allowed(f, {"com.example.BarTest#testC"}))

    def test_class_level_match_covers_all_methods(self):
        f = caf.FailedTest("com.example.BarTest", "testD", "Unit Tests")
        self.assertTrue(caf.is_allowed(f, {"com.example.BarTest"}))

    def test_no_match(self):
        f = caf.FailedTest("com.example.BarTest", "testD", "Unit Tests")
        self.assertFalse(caf.is_allowed(f, set()))


# ---------------------------------------------------------------------------
# Parsing
# ---------------------------------------------------------------------------


class ParseFailuresTests(unittest.TestCase):
    def test_collects_failures_and_errors_but_not_passes_or_skips(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-pass.xml", PASSING_XML)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            _write(directory, "TEST-error.xml", ERROR_XML)
            _write(directory, "TEST-skip.xml", SKIPPED_XML)
            failures = caf.parse_failures(directory, "Unit Tests")
            qualified = sorted(f.qualified for f in failures)
            self.assertEqual(
                qualified,
                ["com.example.BarTest#testD", "com.example.BazTest#testE"],
            )

    def test_ignores_non_test_xml(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "other.xml", FAILING_XML)
            self.assertEqual(caf.parse_failures(directory, "Unit Tests"), [])


# ---------------------------------------------------------------------------
# main() exit codes
# ---------------------------------------------------------------------------


class MainExitCodeTests(unittest.TestCase):
    def _run(self, argv):
        buf = io.StringIO()
        with redirect_stdout(buf):
            code = caf.main(argv)
        return code, buf.getvalue()

    def test_passes_when_no_failures(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-pass.xml", PASSING_XML)
            code, out = self._run([str(directory), "--suite-label", "Unit Tests"])
            self.assertEqual(code, 0)
            self.assertIn("No test failures", out)

    def test_fails_on_unallowlisted_failure(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            code, out = self._run([str(directory), "--suite-label", "Unit Tests"])
            self.assertEqual(code, 1)
            self.assertIn("Blocking test failures", out)
            self.assertIn("com.example.BarTest#testD", out)

    def test_passes_when_failure_is_allowlisted_by_method(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            allow = _write(directory, "allow.txt", "com.example.BarTest#testD\n")
            code, out = self._run(
                [
                    "--allowlist",
                    str(allow),
                    str(directory),
                    "--suite-label",
                    "Unit Tests",
                ]
            )
            self.assertEqual(code, 0)
            self.assertIn("allowlisted", out)

    def test_passes_when_failure_is_allowlisted_by_class(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            allow = _write(directory, "allow.txt", "com.example.BarTest\n")
            code, _ = self._run(
                [
                    "--allowlist",
                    str(allow),
                    str(directory),
                    "--suite-label",
                    "Unit Tests",
                ]
            )
            self.assertEqual(code, 0)

    def test_fails_when_one_of_several_failures_is_not_allowlisted(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            _write(directory, "TEST-error.xml", ERROR_XML)
            allow = _write(directory, "allow.txt", "com.example.BarTest#testD\n")
            code, out = self._run(
                [
                    "--allowlist",
                    str(allow),
                    str(directory),
                    "--suite-label",
                    "Unit Tests",
                ]
            )
            self.assertEqual(code, 1)
            self.assertIn("com.example.BazTest#testE", out)

    def test_missing_directory_is_skipped_not_fatal(self):
        code, _out = self._run(["/no/such/dir", "--suite-label", "Unit Tests"])
        self.assertEqual(code, 0)

    def test_failure_outcome_without_test_failure_is_an_infra_failure(self):
        # Mirrors issue #307: a step aborts (date error) before producing any
        # failing JUnit XML. The directory has only passing results, yet the
        # step outcome is `failure`, so the build must still fail.
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-pass.xml", PASSING_XML)
            code, out = self._run(
                [
                    str(directory),
                    "--suite-label",
                    "E2E Tests",
                    "--outcome",
                    "failure",
                ]
            )
            self.assertEqual(code, 1)
            self.assertIn("infrastructure", out)
            self.assertIn("E2E Tests", out)

    def test_failure_outcome_with_allowlisted_failure_still_passes(self):
        # The only failure is allowlisted, which fully explains the `failure`
        # outcome, so it is not an infra failure and the build passes.
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            allow = _write(directory, "allow.txt", "com.example.BarTest#testD\n")
            code, _ = self._run(
                [
                    "--allowlist",
                    str(allow),
                    str(directory),
                    "--suite-label",
                    "E2E Tests",
                    "--outcome",
                    "failure",
                ]
            )
            self.assertEqual(code, 0)

    def test_success_outcome_is_not_an_infra_failure(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-pass.xml", PASSING_XML)
            code, _ = self._run(
                [
                    str(directory),
                    "--suite-label",
                    "Unit Tests",
                    "--outcome",
                    "success",
                ]
            )
            self.assertEqual(code, 0)


LAUNCHER_ANR = (
    "10-17 13:46:05.120   558  5100 E ActivityManager: ANR in com.google.android.apps.nexuslauncher"
)
MOCK_CAMERA_ANR = (
    "10-17 13:47:41.900   558  5485 E ActivityManager: ANR in com.google.android.GoogleCamera "
    "(com.google.android.GoogleCamera/com.gb4pc.mockcamera.MockCameraActivity)"
)
BAR_TEST_D_STARTED = (
    "10-17 13:46:00.000  4982  4998 I TestRunner: started: testD(com.example.BarTest)"
)
BAR_TEST_D_FINISHED = (
    "10-17 13:46:10.000  4982  4998 I TestRunner: finished: testD(com.example.BarTest)"
)


def _suites(root: Path, *labels: str, on_emulator: bool = True) -> list[str]:
    """``<dir> --suite-label <label>`` for each label, each dir under *root*."""
    argv: list[str] = []
    for label in labels:
        argv += [str(root / label), "--suite-label", label]
        if on_emulator:
            argv.append("--on-emulator")
    return argv


class EmulatorStallTests(unittest.TestCase):
    """Issues #1334 and #1454: a stalled run's emulator-suite failures are infra failures."""

    def _run(self, directory: Path, recording: list[str], *extra: str, suites=None):
        logcat = _write(directory, "stall-logcat.txt", "\n".join(recording) + "\n")
        stall_list = directory / "out" / "stall-failures.txt"
        if suites is None:
            suites = [str(directory), "--suite-label", "E2E Tests", "--outcome", "failure"]
            suites.append("--on-emulator")
        argv = [*extra, "--logcat", str(logcat), "--stall-list", str(stall_list), *suites]
        buf = io.StringIO()
        with redirect_stdout(buf):
            code = caf.main(argv)
        listed = stall_list.read_text(encoding="utf-8") if stall_list.exists() else None
        return code, buf.getvalue(), listed

    def test_failure_after_launcher_anr_is_a_stall_failure(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            code, out, listed = self._run(
                directory, [BAR_TEST_D_STARTED, LAUNCHER_ANR, BAR_TEST_D_FINISHED]
            )
        self.assertEqual(code, 1)
        self.assertIn("emulator stall", out)
        self.assertIn(LAUNCHER_ANR, out)
        self.assertNotIn("Blocking test failures", out)
        self.assertEqual(listed, "com.example.BarTest#testD\n")

    def test_failure_after_mock_camera_anr_stays_a_test_failure(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            code, out, listed = self._run(
                directory, [BAR_TEST_D_STARTED, MOCK_CAMERA_ANR, BAR_TEST_D_FINISHED]
            )
        self.assertEqual(code, 1)
        self.assertIn("Blocking test failures", out)
        self.assertNotIn("emulator stall", out)
        self.assertEqual(listed, "")

    def test_failure_before_launcher_anr_is_a_stall_failure(self):
        # The rule is run-wide: where in the run the ANR fell does not matter.
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            code, out, listed = self._run(
                directory, [BAR_TEST_D_STARTED, BAR_TEST_D_FINISHED, LAUNCHER_ANR]
            )
        self.assertEqual(code, 1)
        self.assertNotIn("Blocking test failures", out)
        self.assertEqual(listed, "com.example.BarTest#testD\n")

    def test_every_emulator_suite_failure_is_a_stall_failure(self):
        # Neither failing test has a TestRunner line in the recording.
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            for label, xml in (("Instrumented Tests", ERROR_XML), ("E2E Tests", FAILING_XML)):
                (root / label).mkdir()
                _write(root / label, "TEST-x.xml", xml)
            code, out, listed = self._run(
                root, [LAUNCHER_ANR], suites=_suites(root, "Instrumented Tests", "E2E Tests")
            )
        self.assertEqual(code, 1)
        self.assertNotIn("Blocking test failures", out)
        self.assertEqual(out.count(LAUNCHER_ANR), 1)
        self.assertIn("[Instrumented Tests] com.example.BazTest#testE", out)
        self.assertIn("[E2E Tests] com.example.BarTest#testD", out)
        self.assertEqual(listed, "com.example.BazTest#testE\ncom.example.BarTest#testD\n")

    def test_missing_recording_classifies_nothing(self):
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            stall_list = directory / "stall-failures.txt"
            buf = io.StringIO()
            with redirect_stdout(buf):
                code = caf.main(
                    [
                        "--logcat",
                        str(directory / "absent.txt"),
                        "--stall-list",
                        str(stall_list),
                        str(directory),
                        "--suite-label",
                        "E2E Tests",
                        "--on-emulator",
                    ]
                )
            self.assertEqual(code, 1)
            self.assertIn("Blocking test failures", buf.getvalue())
            self.assertEqual(stall_list.read_text(encoding="utf-8"), "")

    def test_allowlisted_stall_failure_passes_but_is_still_listed(self):
        # The allowlist decides the exit code; the stall list still skips the ticket.
        with tempfile.TemporaryDirectory() as d:
            directory = Path(d)
            _write(directory, "TEST-fail.xml", FAILING_XML)
            allow = _write(directory, "allow.txt", "com.example.BarTest#testD\n")
            code, out, listed = self._run(
                directory,
                [BAR_TEST_D_STARTED, LAUNCHER_ANR, BAR_TEST_D_FINISHED],
                "--allowlist",
                str(allow),
            )
        self.assertEqual(code, 0)
        self.assertIn("allowlisted", out)
        self.assertEqual(listed, "com.example.BarTest#testD\n")

    def test_unit_test_failure_in_a_stalled_run_still_blocks(self):
        # Unit tests run on the JVM, so a stall cannot explain their failures.
        with tempfile.TemporaryDirectory() as d:
            root = Path(d)
            for label, xml in (("Unit Tests", ERROR_XML), ("E2E Tests", FAILING_XML)):
                (root / label).mkdir()
                _write(root / label, "TEST-x.xml", xml)
            suites = _suites(root, "Unit Tests", on_emulator=False) + _suites(root, "E2E Tests")
            code, out, listed = self._run(root, [LAUNCHER_ANR], suites=suites)
        self.assertEqual(code, 1)
        self.assertIn(
            "Blocking test failures (not on allowlist):\n"
            "  - [Unit Tests] com.example.BazTest#testE\n",
            out,
        )
        self.assertEqual(listed, "com.example.BarTest#testD\n")


STALL_FIXTURES = Path(__file__).parent / "fixtures" / "emulator_stalls"
GALLERY = "com.gb4pc.e2e.GalleryButtonVisualE2ETest"
TEST5A = f"{GALLERY}#test5a_secureCameraLockedPopulatedGalleryShowsGreen"


class RecordedStallRunTests(unittest.TestCase):
    """Run 46238747912: the gate on the stall run's own recording and JUnit XML (#1454)."""

    def test_every_gallery_failure_of_the_stall_run_is_a_stall_failure(self):
        with tempfile.TemporaryDirectory() as d:
            # A test-owned allowlist, so fixing test5a does not break this test.
            allow = _write(Path(d), "allow.txt", f"{TEST5A}\n")
            stall_list = Path(d) / "stall-failures.txt"
            buf = io.StringIO()
            with redirect_stdout(buf):
                code = caf.main(
                    [
                        "--allowlist",
                        str(allow),
                        "--logcat",
                        str(STALL_FIXTURES / "run-46238747912-stall.txt"),
                        "--stall-list",
                        str(stall_list),
                        str(STALL_FIXTURES / "run-46238747912-e2e-test-results"),
                        "--suite-label",
                        "E2E Tests",
                        "--outcome",
                        "failure",
                        "--on-emulator",
                    ]
                )
            listed = stall_list.read_text(encoding="utf-8").splitlines()
        out = buf.getvalue()
        unallowed = [
            f"{GALLERY}#{method}"
            for method in (
                "test0_smokeGreenFeedVisible",
                "test1a_overlayShowsBlueAtConfiguredPosition",
                "test1b_overlayBlueIsSquare",
                "test1c_overlayOuterIsSquircle",
                "test2a_emptyGalleryNoGreenAfterTap",
                "test3a_populatedGalleryShowsGreenAfterTap",
                "test4a_secureCameraLockedEmptyGalleryNoGreen",
            )
        ]
        self.assertEqual(code, 1)
        self.assertEqual(sorted(listed), sorted([*unallowed, TEST5A]))
        self.assertNotIn("Blocking test failures", out)
        stall_section = out.split("Infrastructure failures from an emulator stall")[1]
        for name in unallowed:
            self.assertIn(f"[E2E Tests] {name}\n", stall_section)
        self.assertNotIn(TEST5A, stall_section)
        self.assertIn(f"[E2E Tests] {TEST5A}\n", out.split("Allowed (red-to-green)")[1])
        # The three Pixel Launcher records, named once each; no mock-app record.
        self.assertEqual(out.count("ANR in com.google.android.apps.nexuslauncher"), 3)
        self.assertNotIn("ANR in com.google.android.GoogleCamera", out)
        self.assertNotIn("ANR in com.gb4pc.mockgallery", out)


class ParseArgsTests(unittest.TestCase):
    def test_requires_suite_label(self):
        with self.assertRaises(SystemExit) as cm:
            caf.parse_args(["somedir"])
        self.assertEqual(cm.exception.code, 2)

    def test_allowlist_requires_value(self):
        with self.assertRaises(SystemExit) as cm:
            caf.parse_args(["--allowlist"])
        self.assertEqual(cm.exception.code, 2)

    def test_parses_allowlist_and_specs(self):
        options, specs = caf.parse_args(
            [
                "--allowlist",
                "a.txt",
                "dir1",
                "--suite-label",
                "Unit Tests",
                "dir2",
                "--suite-label",
                "E2E Tests",
            ]
        )
        self.assertEqual(options.allowlist, Path("a.txt"))
        self.assertEqual(
            specs,
            [
                caf.SuiteSpec(Path("dir1"), "Unit Tests", ""),
                caf.SuiteSpec(Path("dir2"), "E2E Tests", ""),
            ],
        )

    def test_parses_logcat_and_stall_list_in_any_order(self):
        options, specs = caf.parse_args(
            [
                "--stall-list",
                "out.txt",
                "--allowlist",
                "a.txt",
                "--logcat",
                "rec.txt",
                "dir1",
                "--suite-label",
                "E2E Tests",
            ]
        )
        self.assertEqual(
            options,
            caf.GateOptions(
                allowlist=Path("a.txt"), logcat=Path("rec.txt"), stall_list=Path("out.txt")
            ),
        )
        self.assertEqual(specs, [caf.SuiteSpec(Path("dir1"), "E2E Tests", "")])

    def test_repeated_leading_option_is_rejected(self):
        with self.assertRaises(SystemExit) as cm:
            caf.parse_args(["--allowlist", "a", "--allowlist", "b", "d", "--suite-label", "X"])
        self.assertEqual(cm.exception.code, 2)

    def test_logcat_requires_value(self):
        with self.assertRaises(SystemExit) as cm:
            caf.parse_args(["--logcat"])
        self.assertEqual(cm.exception.code, 2)

    def test_parses_outcome(self):
        _, specs = caf.parse_args(
            [
                "dir1",
                "--suite-label",
                "Unit Tests",
                "--outcome",
                "success",
                "dir2",
                "--suite-label",
                "E2E Tests",
                "--outcome",
                "failure",
            ]
        )
        self.assertEqual(
            specs,
            [
                caf.SuiteSpec(Path("dir1"), "Unit Tests", "success"),
                caf.SuiteSpec(Path("dir2"), "E2E Tests", "failure"),
            ],
        )

    def test_outcome_requires_value(self):
        with self.assertRaises(SystemExit) as cm:
            caf.parse_args(["dir1", "--suite-label", "Unit Tests", "--outcome"])
        self.assertEqual(cm.exception.code, 2)

    def test_parses_on_emulator_before_or_after_outcome(self):
        _, specs = caf.parse_args(
            [
                "dir1",
                "--suite-label",
                "Unit Tests",
                "dir2",
                "--suite-label",
                "Instrumented Tests",
                "--on-emulator",
                "--outcome",
                "failure",
                "dir3",
                "--suite-label",
                "E2E Tests",
                "--outcome",
                "success",
                "--on-emulator",
            ]
        )
        self.assertEqual(
            specs,
            [
                caf.SuiteSpec(Path("dir1"), "Unit Tests", "", on_emulator=False),
                caf.SuiteSpec(Path("dir2"), "Instrumented Tests", "failure", on_emulator=True),
                caf.SuiteSpec(Path("dir3"), "E2E Tests", "success", on_emulator=True),
            ],
        )

    def test_repeated_suite_option_is_rejected(self):
        for repeated in (
            ["--on-emulator", "--on-emulator"],
            ["--outcome", "success", "--outcome", "failure"],
        ):
            with self.subTest(repeated=repeated), self.assertRaises(SystemExit) as cm:
                caf.parse_args(["dir1", "--suite-label", "E2E Tests", *repeated])
            self.assertEqual(cm.exception.code, 2)


if __name__ == "__main__":
    unittest.main()
