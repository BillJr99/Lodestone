#!/usr/bin/env python3
"""Each simulator picture against the screen it was meant to show.

The simulator writes target/sim/shots.tsv (name, the screen's name) as it draws. This reads it
and fails when a picture's screen is not the expected one, so a stale key path cannot quietly
put the wrong screen in the manual. Run from tools/lodestone/screenshots.sh after a draw.
"""
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[3]
MANIFEST = "target/sim/shots.tsv"
# The pictures whose screen a stale key path would most likely change, with the screen each
# names. The boot pictures are drawn directly (no Screen), so they have no title and are absent.
EXPECTED = {
    "home-scope": "Home",
    "home-activity": "Home",
    "home-ch": "Home",
    "home-scope-ch": "Home",
    "home-activity-ch": "Home",
    "location-codes": "Location codes",
    "confirm": "Confirm",
    "save-channel": "Save as channel",
    "text": "Text entry",
    "help": "Holds",
}


def main() -> int:
    path = ROOT / MANIFEST
    if not path.is_file():
        print(f"{MANIFEST}: missing (run tools/lodestone/screenshots.sh)", file=sys.stderr)
        return 1
    seen: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        parts = line.split("\t")
        if len(parts) == 2:
            seen[parts[0]] = parts[1]
    issues = []
    for name, want in EXPECTED.items():
        got = seen.get(name)
        if got is None:
            issues.append(f"{name}: not in {MANIFEST}")
        elif got != want:
            issues.append(f"{name}: {got!r}, expected {want!r}")
    print("\n".join(issues) if issues else f"{len(EXPECTED)} shot titles match")
    return bool(issues)


if __name__ == "__main__":
    raise SystemExit(main())
