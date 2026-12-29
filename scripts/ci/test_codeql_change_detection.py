#!/usr/bin/env python3
"""Guard: codeql.yml's detect-changes job runs analyze-kotlin when it should.

On a pull request, `detect-changes` in `.github/workflows/codeql.yml` pipes
the changed paths through `grep -E` and runs `analyze-kotlin` only if a path
matches `KOTLIN_CHANGED`'s pattern. These tests read that pattern out of the
workflow and run it through `grep -E`, the same tool the job uses, so they
exercise the pattern the job runs rather than a copy of it.
"""

import re
import shutil
import subprocess
import unittest
from pathlib import Path

WORKFLOW = Path(__file__).resolve().parents[2] / ".github" / "workflows" / "codeql.yml"

PATTERN_LINE = re.compile(
    r"""^\s*KOTLIN_CHANGED=\$\(echo "\$CHANGED" \| grep -E '([^']*)' \|\| true\)\s*$""",
    re.MULTILINE,
)


def kotlin_pattern():
    matches = PATTERN_LINE.findall(WORKFLOW.read_text(encoding="utf-8"))
    if len(matches) != 1:
        raise AssertionError(
            f"expected one KOTLIN_CHANGED grep line in {WORKFLOW}, found {len(matches)}"
        )
    return matches[0]


def triggers_kotlin(path):
    grep = shutil.which("grep")
    if grep is None:
        raise AssertionError("grep not found on PATH")
    result = subprocess.run(
        [grep, "-E", kotlin_pattern()],
        input=path + "\n",
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode not in (0, 1):
        raise AssertionError(f"grep failed: {result.stderr}")
    return result.returncode == 0


class KotlinChangeDetectionTest(unittest.TestCase):
    def test_kotlin_sources_trigger(self):
        for path in (
            "app/src/main/java/com/gb4pc/OverlayManager.kt",
            "app/build.gradle.kts",
            "app/src/main/java/com/gb4pc/Legacy.java",
        ):
            with self.subTest(path=path):
                self.assertTrue(triggers_kotlin(path))

    def test_editing_this_workflow_triggers(self):
        self.assertTrue(triggers_kotlin(".github/workflows/codeql.yml"))

    def test_other_files_do_not_trigger(self):
        for path in (
            ".github/workflows/build.yml",
            ".github/workflows/codeql.yml.bak",
            "docs/.github/workflows/codeql.yml",
            ".github/workflows/codeqlXyml",
            "README.md",
            "scripts/ci/test_codeql_change_detection.py",
        ):
            with self.subTest(path=path):
                self.assertFalse(triggers_kotlin(path))


if __name__ == "__main__":
    unittest.main()
