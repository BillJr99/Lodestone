#!/usr/bin/env python3
"""Extract companion test failures from JUnit XML into gate evidence.

Usage: companion-failures.py --results DIR --log LOG --evidence DIR

Writes <evidence>/companion-failures.txt with one "class.method: message"
line per <failure>/<error> (plus the first assertion line), copies the
failing XML files into <evidence>/companion-test-results/, and appends
the same lines to LOG. On a clean run (no failures) it removes any stale
companion-failures.txt and writes nothing. Always exits 0: evidence
collection must never fail the gate.
"""
import argparse
import glob
import os
import shutil
import sys
import xml.etree.ElementTree as ET


def collect(results_dir):
    """Return (lines, failing_files) for every failure/error in results_dir."""
    lines = []
    failing = []
    for path in sorted(glob.glob(os.path.join(results_dir, "*.xml"))):
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError:
            continue
        bad = False
        for case in root.iter("testcase"):
            for child in case:
                if child.tag not in ("failure", "error"):
                    continue
                bad = True
                klass = case.get("classname") or root.get("name") or ""
                method = case.get("name") or ""
                message = (child.get("message") or "").strip().splitlines()
                first = message[0] if message else ""
                text = (child.text or "").strip().splitlines()
                if not first and text:
                    first = text[0]
                lines.append(f"{klass}.{method}: {first}" if first else f"{klass}.{method}")
        if bad:
            failing.append(path)
    return lines, failing


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--results", required=True, help="JUnit XML results directory")
    ap.add_argument("--log", required=True, help="companion.log to append failure lines to")
    ap.add_argument("--evidence", required=True, help="gate-evidence directory")
    args = ap.parse_args(argv)
    try:
        lines, failing = collect(args.results)
        failures_path = os.path.join(args.evidence, "companion-failures.txt")
        out_dir = os.path.join(args.evidence, "companion-test-results")
        shutil.rmtree(out_dir, ignore_errors=True)  # never keep XMLs from an earlier run
        if lines:
            with open(failures_path, "w", encoding="utf-8") as f:
                f.write("\n".join(lines) + "\n")
            os.makedirs(out_dir, exist_ok=True)
            for path in failing:
                shutil.copyfile(path, os.path.join(out_dir, os.path.basename(path)))
            with open(args.log, "a", encoding="utf-8") as f:
                f.write("companion test failures:\n" + "\n".join(lines) + "\n")
        elif os.path.exists(failures_path):
            os.remove(failures_path)
    except Exception as exc:  # evidence collection must never fail the gate
        print(f"companion-failures: {exc}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
