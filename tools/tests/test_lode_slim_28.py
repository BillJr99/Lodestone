#!/usr/bin/env python3
"""Slice 28: the radio drops the POCSAG decoder, its screen, its menu and Cargo entries, and its tables.

Source checks run anywhere. The sizemap check needs the release ELF (`tools/lodestone/gate.sh` builds it) and
skips without one. Before the removal the crate, the receive core, the menu rows and the map symbols are all there.
"""
import os
import subprocess
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
ELF = os.path.join(os.environ.get("CARGO_TARGET_DIR") or os.path.join(ROOT, "target"),
                   "thumbv7em-none-eabihf/release/ferrite")


def read(rel):
    with open(os.path.join(ROOT, rel), encoding="utf-8") as f:
        return f.read()


def exists(rel):
    return os.path.exists(os.path.join(ROOT, rel))


class PocsagGoneTest(unittest.TestCase):
    def test_decoder_crate_and_receive_core_are_gone(self):
        self.assertFalse(exists("digimodes/upocsag"), "the upocsag crate is still there")
        self.assertFalse(exists("crates/ferrite-core/src/pagerrx.rs"), "the pager receive core is still there")
        self.assertFalse(exists("crates/ferrite-app/src/pager.rs"), "the app's pager module is still there")
        self.assertFalse(exists("firmware/src/tasks/radio/pager.rs"), "the firmware pager task is still there")

    def test_cargo_has_no_upocsag_entry(self):
        for rel in ("Cargo.toml", "crates/ferrite-core/Cargo.toml"):
            self.assertNotIn("upocsag", read(rel), f"{rel} still names upocsag")

    def test_menu_has_no_pager_entry(self):
        groups = read("crates/ferrite-app/src/screens/groups.rs")
        for token in ("POCSAG|", "Pager mode", "Pager frequency"):
            self.assertNotIn(token, groups, f"the menu still has {token!r}")

    def test_no_pocsag_symbols_in_the_release_sizemap(self):
        if not os.path.exists(ELF):
            self.skipTest(f"no release ELF in this host-only run: {ELF}")
        with tempfile.TemporaryDirectory() as tmp:
            out = os.path.join(tmp, "map.json")
            subprocess.run(["python3", os.path.join(ROOT, "tools/sizemap.py"), ELF, "--json", out],
                           check=True, capture_output=True, text=True)
            text = read_abs(out).lower()
        for token in ("pocsag", "pagerrx"):
            self.assertNotIn(token, text, f"the release sizemap still has {token} symbols")


def read_abs(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


if __name__ == "__main__":
    unittest.main()
