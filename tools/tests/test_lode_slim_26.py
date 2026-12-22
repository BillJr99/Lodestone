#!/usr/bin/env python3
"""Slice 26: the release image's sizemap has no radiosonde decoder symbols.

Run after the release build (`tools/lodestone/gate.sh` builds `target/thumbv7em-none-eabihf/release/ferrite`).
Before the removal the map carries `ferrite_core::sonde` and its tables; after, none.
"""
import os
import subprocess
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
ELF = os.path.join(os.environ.get("CARGO_TARGET_DIR") or os.path.join(ROOT, "target"),
                   "thumbv7em-none-eabihf/release/ferrite")


class SizemapSondeTest(unittest.TestCase):
    def test_no_sonde_symbols_in_the_release_sizemap(self):
        if not os.path.exists(ELF):
            self.skipTest(f"no release ELF in this host-only run: {ELF}")
        with tempfile.TemporaryDirectory() as tmp:
            out = os.path.join(tmp, "map.json")
            subprocess.run(
                ["python3", os.path.join(ROOT, "tools/sizemap.py"), ELF, "--json", out],
                check=True, capture_output=True, text=True)
            with open(out) as f:
                text = f.read()
        self.assertNotIn("sonde", text.lower(), "the release sizemap still has radiosonde symbols")


if __name__ == "__main__":
    unittest.main()
