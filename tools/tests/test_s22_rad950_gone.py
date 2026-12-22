#!/usr/bin/env python3
"""lode-slim-22 red: the radio drops the RAD950 decoder, its screen, its menu
and Cargo entries and its tables.

Run before the removal: the menu and dependency tests fail. Run after: they
pass, and the sizemap test (when the release ELF is built) shows no decoder
symbols left in the image.

    python3 -m unittest discover -s tools/tests -p 'test_s22*'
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
ELF = Path(os.environ.get("CARGO_TARGET_DIR", ROOT / "target")) / "thumbv7em-none-eabihf/release/ferrite"


def code_hits(token):
    """(path, line) hits for token in Rust sources and Cargo manifests, outside
    the removed crate itself and outside docs."""
    hits = []
    for suffix in (".rs", ".toml"):
        for path in ROOT.rglob(f"*{suffix}"):
            if "target" in path.parts or ".dockrun-out" in path.parts:
                continue
            if path.is_relative_to(ROOT / "digimodes/urad950"):
                continue
            try:
                text = path.read_text()
            except (OSError, UnicodeDecodeError):
                continue
            for no, line in enumerate(text.splitlines(), 1):
                if token in line:
                    hits.append(f"{path.relative_to(ROOT)}:{no}: {line.strip()}")
    return hits


class Rad950Gone(unittest.TestCase):
    def test_menu_has_no_rad950_entry(self):
        hits = [h for h in code_hits("Rad950")
                if "/screens/nav.rs" in h or "/screens/mod.rs" in h or "Dest::Rad950" in h or "Screen::Rad950" in h]
        self.assertEqual([], hits, f"RAD950 menu wiring still present:\n" + "\n".join(hits[:10]))

    def test_no_urad950_dependency_or_use(self):
        hits = code_hits("urad950")
        self.assertEqual([], hits, f"urad950 references still present:\n" + "\n".join(hits[:10]))

    def test_sizemap_has_no_decoder_symbols(self):
        if not ELF.is_file():
            self.skipTest(f"{ELF} not built")
        with tempfile.TemporaryDirectory() as d:
            js = Path(d) / "map.json"
            run = subprocess.run(
                [sys.executable, str(TOOLS / "sizemap.py"), "--json", str(js), str(ELF)],
                capture_output=True, text=True,
            )
            if run.returncode != 0:
                raise AssertionError(run.stderr or run.stdout)
            tree = json.load(js.open())["tree"]

        def names(node):
            yield node["name"]
            for child in node.get("children", []):
                yield from names(child)

        bad = sorted({n for n in names(tree) if "rad950" in n.lower()})
        self.assertEqual([], bad, f"decoder symbols left in the image:\n" + "\n".join(bad[:10]))


if __name__ == "__main__":
    unittest.main()
