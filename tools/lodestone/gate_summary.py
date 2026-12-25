#!/usr/bin/env python3
"""Add up one fw gate run's three slices.

    python3 -I tools/lodestone/gate_summary.py DIR

DIR contains gate-evidence-fw-<slice>/status.txt for images, extras and companion
(the layout actions/download-artifact writes). Exits 1 when a slice is missing,
a step other than prep passed in two slices, a required fw step did not pass,
or the companion unit-test count is missing or 0, the bench count is 0, or the
doc-test count was not recorded. A recorded doc-test count of 0 is a pass.

Standard library only.
"""
import os
import re
import subprocess
import sys

SLICES = ("images", "extras", "companion")
PREP = {"nextest", "venv"}
STEP = re.compile(r"^(\S+) rc=(\d+)\b(.*)$")
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def fw_steps():
    out = subprocess.check_output(
        ["bash", os.path.join(ROOT, "tools/lodestone/gate.sh"), "--steps", "full", "--part", "fw"],
        text=True,
    )
    return out.split()


def load(path):
    """(step, rc, tail) lines, or None when the file is absent."""
    if not os.path.isfile(path):
        return None
    rows = []
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            m = STEP.match(line.strip())
            if m:
                rows.append((m.group(1), int(m.group(2)), m.group(3)))
    return rows


def count_of(rows, step, pattern):
    for name, _rc, tail in rows:
        if name == step:
            m = re.search(pattern, tail)
            return int(m.group(1)) if m else None
    return None


def check(directory):
    """(lines to print, exit status)."""
    lines, bad = [], []
    loaded = {}
    for slice_ in SLICES:
        path = os.path.join(directory, "gate-evidence-fw-" + slice_, "status.txt")
        rows = load(path)
        loaded[slice_] = rows
        if rows is None:
            bad.append("slice %s uploaded no status.txt" % slice_)
            lines.append("slice %s: missing" % slice_)
        else:
            lines.append("slice %s: %d steps" % (slice_, len(rows)))
    steps = fw_steps()
    lines.append("CHECKS " + " ".join(steps))
    owners = {}
    for slice_, rows in loaded.items():
        if not rows:
            continue
        for name, _rc, _tail in rows:
            if name in PREP:
                continue
            owners.setdefault(name, []).append(slice_)
    for name, where in sorted(owners.items()):
        if len(where) > 1:
            bad.append("%s passed in %s" % (name, " and ".join(where)))
    merged = os.path.join(directory, "status.txt")
    with open(merged, "w", encoding="utf-8") as fh:
        for slice_ in SLICES:
            rows = loaded[slice_]
            if not rows:
                continue
            for name, rc, tail in rows:
                fh.write("%s rc=%d%s\n" % (name, rc, tail))
    env = dict(os.environ, GATE_EVIDENCE=directory, GATE_WORK=directory)
    # verdict reads status.txt beside the evidence dir. An empty merge still fails closed.
    verdict = subprocess.run(
        ["bash", os.path.join(ROOT, "tools/lodestone/gate.sh"), "--verdict", "full", "--part", "fw"],
        text=True, capture_output=True, env=env,
    )
    if verdict.returncode != 0:
        bad.append("verdict failed")
        lines.extend("gate: " + ln for ln in verdict.stderr.splitlines() if ln.startswith("gate:"))
    companion = []
    for rows in loaded.values():
        if rows:
            companion.extend(rows)
    n = count_of(companion, "companion-tests", r"(\d+) run")
    bench = count_of(companion, "ci-bench-tests", r"(\d+) passed")
    docs = count_of(companion, "ci-doctests", r"(\d+) passed")
    lines.append("TESTS companion=%s bench=%s doctests=%s" % (
        "missing" if n is None else n,
        "missing" if bench is None else bench,
        "missing" if docs is None else docs,
    ))
    if n is None or n == 0:
        bad.append("companion tests: %s" % ("missing count" if n is None else "0 run"))
    if bench == 0:
        bad.append("ci-bench-tests: 0 passed")
    if docs is None:
        bad.append("ci-doctests: missing count")
    lines.extend("FAILED " + b for b in bad)
    return lines, 1 if bad else 0


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 1:
        print("usage: gate_summary.py DIR", file=sys.stderr)
        return 2
    lines, rc = check(argv[0])
    print("\n".join(lines))
    return rc


if __name__ == "__main__":
    sys.exit(main())
