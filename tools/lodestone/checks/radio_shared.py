#!/usr/bin/env python3
"""The third_party/radio-shared copy is still the pinned Galena tree.

Compares every copied file against third_party/radio-shared/SHA256SUMS and
checks SOURCE names the pinned commit. One changed byte fails. Run from the
repository root: ``python3 tools/lodestone/checks/radio_shared.py``.
"""
import hashlib
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent.parent
SHARED = ROOT / "third_party" / "radio-shared"


def verify(root=ROOT):
    """Problems with the pinned copy (empty list: the copy matches)."""
    shared = root / "third_party" / "radio-shared"
    sums = shared / "SHA256SUMS"
    source = shared / "SOURCE"
    if not sums.is_file():
        return [f"{sums} is missing"]
    if not source.is_file():
        return [f"{source} is missing"]
    if "Galena" not in source.read_text(encoding="utf-8"):
        return [f"{source} does not name the Galena commit"]
    problems = []
    wanted = {}
    for line in sums.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line:
            continue
        digest, _, name = line.partition("  ")
        if not digest or not name:
            return [f"{sums} has a bad line: {line}"]
        wanted[name] = digest
    have = set()
    for path in sorted(shared.rglob("*")):
        if not path.is_file() or path in (sums, source):
            continue
        rel = path.relative_to(shared).as_posix()
        have.add(rel)
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        if rel not in wanted:
            problems.append(f"{rel} is not in SHA256SUMS")
        elif digest != wanted[rel]:
            problems.append(f"{rel} changed: SHA256SUMS says {wanted[rel]}, file is {digest}")
    for rel in sorted(set(wanted) - have):
        problems.append(f"{rel} is in SHA256SUMS but missing")
    return problems


def main():
    problems = verify()
    if problems:
        sys.exit("radio-shared copy drift:\n  " + "\n  ".join(problems))
    print(f"radio-shared: {SHARED} matches SHA256SUMS")


if __name__ == "__main__":
    main()
