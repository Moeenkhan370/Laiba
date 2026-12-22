#!/usr/bin/env python3
"""Fail CI for CodeQL errors or high/critical security findings."""
from __future__ import annotations

import json
import sys
from pathlib import Path


def main() -> int:
    root = Path(sys.argv[1] if len(sys.argv) > 1 else "sarif-results")
    reports = sorted(root.rglob("*.sarif")) if root.exists() else []
    if not reports:
        print(f"ERROR: CodeQL SARIF output missing or empty: {root}", file=sys.stderr)
        return 2

    failures = []
    for report in reports:
        try:
            document = json.loads(report.read_text(encoding="utf-8"))
        except Exception as error:
            print(f"ERROR: Cannot parse {report}: {error}", file=sys.stderr)
            return 2

        for run in document.get("runs", []):
            rules = run.get("tool", {}).get("driver", {}).get("rules", [])
            for finding in run.get("results", []):
                index = finding.get("ruleIndex")
                rule = rules[index] if isinstance(index, int) and 0 <= index < len(rules) else {}
                rule_id = finding.get("ruleId", rule.get("id", "unknown"))
                result_props = finding.get("properties", {})
                rule_props = rule.get("properties", {})
                raw_severity = result_props.get(
                    "security-severity", rule_props.get("security-severity", "0")
                )
                try:
                    security_severity = float(raw_severity)
                except (TypeError, ValueError):
                    security_severity = 0.0

                level = finding.get(
                    "level",
                    rule.get("defaultConfiguration", {}).get("level", "warning"),
                )
                if security_severity >= 7.0 or level == "error":
                    locations = finding.get("locations", [])
                    location = "unknown location"
                    if locations:
                        physical = locations[0].get("physicalLocation", {})
                        artifact = physical.get("artifactLocation", {})
                        region = physical.get("region", {})
                        location = (
                            f"{artifact.get('uri', 'unknown file')}:"
                            f"{region.get('startLine', '?')}"
                        )
                    message = finding.get("message", {}).get("text", "No message")
                    failures.append(
                        f"{rule_id} [{level}, security-severity={security_severity}] "
                        f"{location}: {message}"
                    )

    if failures:
        print("BLOCKING CODEQL FINDINGS:")
        for failure in failures:
            print(f" - {failure}")
        return 1

    print(f"CodeQL SARIF check passed ({len(reports)} report(s); no error or high/critical findings).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
