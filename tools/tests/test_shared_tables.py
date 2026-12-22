"""The sine and CRC tables have one shared copy in the image.

    python3 -m unittest discover -s tools/tests
"""

import hashlib
import math
import os
import struct
import subprocess
import sys
import tempfile
import tomllib
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TARGET = Path(os.environ.get("CARGO_TARGET_DIR") or ROOT / "target")
ELF = TARGET / "thumbv7em-none-eabihf/release/ferrite"
TOOLS = ROOT / "tools"

SINE_HASH = "fc520fdf7aa124616dfa86115972f7ec98f53b8eb26d634eeea790d7bac692c9"
CRC32_HASH = "12f3e0576d447eb37b36d82ba0c1c5481b8f0d12fdc70347ce4a076b229d4c86"


def sine_table():
    """The shared quarter-wave table: sin(2 pi k / 4096) in Q15 (udsp::trig)."""
    out = []
    for k in range(1025):
        x = 2.0 * math.pi * k / 4096.0
        s = 0.0
        term = x
        n = 1
        while n < 30:
            s += term
            term = -term * x * x / ((n + 1) * (n + 2))
            n += 2
        v = s * 32767.0 + 0.5
        out.append(32767 if v >= 32767.0 else int(v))
    return struct.pack("<1025H", *out)


def crc32_table():
    """The shared CRC-32 table (ferrite_core::reader)."""
    out = []
    for i in range(256):
        c = i
        for _ in range(8):
            c = (0xEDB88320 ^ (c >> 1)) if (c & 1) else (c >> 1)
        out.append(c)
    return struct.pack("<256I", *out)


def leaves(node, path=()):
    if node.get("children"):
        for child in node["children"]:
            yield from leaves(child, path + (node.get("name"),))
    else:
        yield path, node


def run(cmd):
    return subprocess.run(cmd, capture_output=True, text=True, check=True).stdout


class LockRecordsTheDependency(unittest.TestCase):
    """`cargo fw --locked` refuses a lock that does not match the manifests. The RAD950 crate, which used the shared
    sine table, left the radio in size-cut slice 22; the FSK modem still depends on `udsp` for it."""

    def test_the_lock_records_the_uafsk_udsp_dependency(self):
        lock = tomllib.loads((ROOT / "Cargo.lock").read_text())
        uafsk = next(p for p in lock["package"] if p["name"] == "uafsk")
        self.assertIn("udsp", uafsk.get("dependencies", []), f"uafsk block: {uafsk}")


class SharedTables(unittest.TestCase):
    def setUp(self):
        if not ELF.is_file():
            self.skipTest(f"{ELF} not built")

    def test_one_symbol_per_table_in_the_sizemap(self):
        with tempfile.TemporaryDirectory() as d:
            js = Path(d) / "map.json"
            run([sys.executable, str(TOOLS / "sizemap.py"), "--json", str(js), str(ELF)])
            import json

            with js.open() as fh:
                tree = json.load(fh)["tree"]
        found = list(leaves(tree))
        sine = [(p, n) for p, n in found if n["name"] == "SIN" and "udsp" in p and "trig" in p]
        self.assertEqual(len(sine), 1, f"udsp::trig::SIN leaves: {sine}")
        self.assertEqual(sine[0][1]["size"], 2050)
        self.assertFalse(
            any(n["name"] == "SIN_QTR" and "urad950" in p for p, n in found),
            "urad950 still carries its own quarter-wave table",
        )
        crc = [
            (p, n)
            for p, n in found
            if n["name"] == "CRC_TABLE" and p[-2] == "ferrite-core" and p[-1] == "reader.rs"
        ]
        self.assertEqual(len(crc), 1, f"ferrite_core::reader::CRC_TABLE leaves: {crc}")
        self.assertEqual(crc[0][1]["size"], 1024)
        self.assertFalse(
            any(n["name"] == "CRC32_TABLE" and "ferrite-store" in p for p, n in found),
            "ferrite-store still carries its own CRC table",
        )

    def test_the_shared_tables_hash_to_the_known_values(self):
        syms = {}
        for line in run(["arm-none-eabi-nm", "-S", "-C", str(ELF)]).splitlines():
            parts = line.split()
            if len(parts) >= 4:
                # GNU nm -S prints the address and the size in the same radix (hex by default).
                syms[parts[3]] = (int(parts[0], 16), int(parts[1], 16))
        sys.path.insert(0, str(TOOLS))
        import sizemap

        img = sizemap.Image(str(ELF))
        sine = syms["udsp::trig::SIN"]
        crc = syms["ferrite_core::reader::CRC_TABLE"]
        sine_bytes = img.img[img.off(sine[0]):img.off(sine[0]) + sine[1]]
        crc_bytes = img.img[img.off(crc[0]):img.off(crc[0]) + crc[1]]
        self.assertEqual(sine_bytes, sine_table())
        self.assertEqual(crc_bytes, crc32_table())
        self.assertEqual(hashlib.sha256(sine_bytes).hexdigest(), SINE_HASH)
        self.assertEqual(hashlib.sha256(crc_bytes).hexdigest(), CRC32_HASH)


if __name__ == "__main__":
    unittest.main()
