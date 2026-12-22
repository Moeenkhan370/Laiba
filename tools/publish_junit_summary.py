#!/usr/bin/env python3
"""Publish every Gradle JVM unit-test result to the GitHub Actions job summary."""
from __future__ import annotations

import os
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPORT_DIR = ROOT / "app/build/test-results/testDebugUnitTest"


def main() -> int:
    reports = sorted(REPORT_DIR.glob("TEST-*.xml"))
    lines = ["## Laiba JVM unit-test results", ""]

    if not reports:
        lines += [
            "No Gradle JUnit XML reports were produced. Check the preceding "
            "Gradle step for compilation or test-discovery errors.",
            "",
        ]
        summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
        rendered = "\n".join(lines) + "\n"
        if summary_path:
            with open(summary_path, "a", encoding="utf-8") as output:
                output.write(rendered)
        else:
            sys.stdout.write(rendered)
        return 0

    cases: list[tuple[str, str, str, str]] = []
    totals = {"passed": 0, "failed": 0, "errors": 0, "skipped": 0}

    for report in reports:
        root = ET.parse(report).getroot()
        for case in root.iter("testcase"):
            classname = case.attrib.get("classname", "Unknown class")
            name = case.attrib.get("name", "Unnamed test")
            duration = case.attrib.get("time", "")
            if case.find("failure") is not None:
                status = "FAIL"
                totals["failed"] += 1
            elif case.find("error") is not None:
                status = "ERROR"
                totals["errors"] += 1
            elif case.find("skipped") is not None:
                status = "SKIPPED"
                totals["skipped"] += 1
            else:
                status = "PASS"
                totals["passed"] += 1
            cases.append((status, classname, name, duration))

    total = sum(totals.values())
    lines += [
        f"**Total: {total}** · Passed: {totals['passed']} · "
        f"Failed: {totals['failed']} · Errors: {totals['errors']} · "
        f"Skipped: {totals['skipped']}",
        "",
        "| Result | Test class | Test name | Time (s) |",
        "|---|---|---|---:|",
    ]
    for status, classname, name, duration in cases:
        clean_class = classname.replace("|", "\\|").replace("\n", " ")
        clean_name = name.replace("|", "\\|").replace("\n", " ")
        lines.append(f"| {status} | {clean_class} | {clean_name} | {duration} |")
    lines.append("")

    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    rendered = "\n".join(lines) + "\n"
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as output:
            output.write(rendered)
    else:
        sys.stdout.write(rendered)

    return 1 if totals["failed"] or totals["errors"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
