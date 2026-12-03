#!/usr/bin/env python3
"""Decide whether the emulator stalled during a CI run (issues #1334 and #1454).

A system or launcher ANR raises a dialog that takes focus from the running tests.
Reading the CI's logcat recording (ActivityManager errors and TestRunner lines),
this finds each ANR in a ``STALL_PROCESSES`` process. A run whose recording holds
one is stalled, and the gate counts every failure of an emulator suite in it as
a stall failure.

- The rule is run-wide: a stall's failures need not fall near its ANR (in run
  46238747912, test1b and test2a failed while no ANR was written). Classifying
  decides only whether tickets are filed; a stalled run still fails, and a real
  failure that coincided with the stall reproduces on the re-run, where it is
  ticketed.
- Own-package ANRs never count: a focused GB4PC overlay produces the same record.
- Other system apps are left out: a background ANR normally shows no dialog.
- The recording's TestRunner lines are not read here; they show where in the run
  an ANR fell, and whether the recording covers every suite.
"""

import re
from collections.abc import Iterable
from pathlib import Path

# Process names, as an ActivityManager "ANR in" record gives them, whose ANR
# dialog can cover a running test. A ``:suffix`` naming a secondary process of
# the same package is ignored.
STALL_PROCESSES = frozenset(
    {
        "system",  # system_server
        "com.android.systemui",
        "com.google.android.apps.nexuslauncher",  # Pixel Launcher, on the CI image
        "com.android.launcher3",  # the AOSP launcher
    }
)

# `10-17 13:47:41.900   558  5485 E ActivityManager: ANR in com.example (com.example/.Main)`
_ANR = re.compile(r"\bActivityManager\s*: ANR in (?P<process>\S+)")


def is_stall_process(process: str) -> bool:
    """True when an ANR in *process* can raise a dialog over a running test."""
    return process.split(":", 1)[0] in STALL_PROCESSES


def find_stall_anrs(lines: Iterable[str]) -> list[str]:
    """Return each qualifying ANR record in *lines*, in order; empty when the run did not stall."""
    return [
        line.strip()
        for line in lines
        if (anr := _ANR.search(line)) and is_stall_process(anr["process"])
    ]


def read_stall_anrs(path: Path) -> list[str]:
    """Read the recording at *path*; empty when it is missing or holds no qualifying ANR."""
    if not path.is_file():
        return []
    with path.open(encoding="utf-8", errors="replace") as recording:
        return find_stall_anrs(recording)
