"""The app's literal strings leave the MCU image through the text pack.

    python3 -m unittest discover -s tools/tests

The slice's ceiling: every `strings` leaf the sizemap attributes to
ferrite-app or ferrite-ui must stay under the budget, so a screen or a
module cannot grow its own prose literals back in. Fonts, images and the
other crates' strings are out of scope; the pack's own body is on the SPI
flash and is not in the image at all.

Both inputs are found by this file, never handed in by the environment:
the firmware ELF under `CARGO_TARGET_DIR` (default the worktree `target/`),
and the pack body under a `build/ferrite-app-*/out` directory.
"""
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TOOLS = ROOT / "tools"
sys.path.insert(0, str(TOOLS))

# The bytes the slice may leave in the image. Measured before the slice on
# the same ELF: 31,938. The slice's goal is about 15 to 25 KB out.
# Re-measured on the merged master (packed hints and the text pack moved string
# bytes around): 13,368 B of literal strings. The guard still fails on any
# increase; lower this only by removing text, never to fit new words.
CEILING = 13_368


def rx_elf():
    """Where a firmware build puts the rx ELF, honouring CARGO_TARGET_DIR."""
    base = Path(os.environ.get("CARGO_TARGET_DIR", ROOT / "target"))
    return base / "thumbv7em-none-eabihf/release/ferrite"


def text_pack():
    """The built text pack body, from a host build of ferrite-app.

    `build.rs` writes `text_en.bin` into cargo's OUT_DIR. Under the
    thumbv7em profile that is
    `target/thumbv7em-none-eabihf/release/build/ferrite-app/out/`.
    Nothing in the repo exports it, so the suite looks there.
    """
    target = Path(os.environ.get("CARGO_TARGET_DIR", ROOT / "target"))
    for base in (target, ROOT / "target"):
        hits = sorted(base.glob("**/text_en.bin"))
        if hits:
            return max(hits, key=lambda p: p.stat().st_mtime)
    return None

def leaves(node, path=()):
    if "children" not in node:
        yield path + (node["name"],), node["size"]
    else:
        for child in node["children"]:
            yield from leaves(child, path + (child["name"],))


def tree(elf=None):
    elf = rx_elf() if elf is None else elf
    with tempfile.TemporaryDirectory() as d:
        js = Path(d) / "map.json"
        run = subprocess.run(
            [sys.executable, str(TOOLS / "sizemap.py"), "--json", str(js), str(elf)],
            capture_output=True, text=True,
        )
        if run.returncode != 0:
            raise AssertionError(run.stderr or run.stdout)
        with js.open() as fh:
            return json.load(fh)["tree"]


class AppStringsCeiling(unittest.TestCase):
    def test_app_string_leaves_stay_under_the_ceiling(self):
        elf = rx_elf()
        if not elf.is_file():
            self.fail(f"{elf} not built; run cargo fw before the python suite")
        rows = [(size, path) for path, size in leaves(tree(elf)) if path[-1] == "strings"]
        app = [(size, path) for size, path in rows
               if any("ferrite-app" in part or "ferrite-ui" in part for part in path)]
        total = sum(size for size, _ in app)
        # A silent no-match would let the ceiling pass with nothing measured.
        self.assertGreater(total, 0, "no app strings leaf found")
        self.assertLessEqual(
            total, CEILING,
            f"ferrite-app and ferrite-ui hold {total} B of literal strings (ceiling {CEILING}); "
            f"largest: {sorted(app, reverse=True)[:5]}",
        )

    def test_the_pack_body_stays_under_its_own_limit(self):
        # The pack is built on the host by build.rs; its body is the SPI part, never in the ELF.
        pack = text_pack()
        self.assertIsNotNone(pack, f"no built text_en.bin under {ROOT / 'target'}")
        self.assertLessEqual(pack.stat().st_size, 65_536, f"{pack} is {pack.stat().st_size} B")


if __name__ == "__main__":
    unittest.main()
