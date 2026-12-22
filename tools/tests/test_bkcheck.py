"""tools/bkcheck.py: defaults() from a register table, dump() for both dump formats, and diff().

    python3 -m unittest discover -s tools/tests -p 'test_bkcheck.py'

Everything here is offline and uses temp dirs only; the datasheet table is
replaced by a tiny temp file so the test never depends on datasheets/ being
present.
"""
import io
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import bkcheck  # noqa: E402

HEADER = "Registers\u2019 Default Value\n"


def write(tmp, name, text):
    path = os.path.join(tmp, name)
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)
    return path


class Defaults(unittest.TestCase):
    def test_tiny_table(self):
        table = HEADER + "\n".join(
            [
                "|REG_00|48x9|family id|",
                "|REG_01|1234|config|",
                "|REG_2A|ABCD|config|",
                "REG_1F<br>5454",
            ]
        )
        with tempfile.TemporaryDirectory() as tmp:
            path = write(tmp, "all.md", table)
            with mock.patch.object(bkcheck, "TABLE", path):
                self.assertEqual(
                    bkcheck.defaults(),
                    {0x00: 0x4829, 0x01: 0x1234, 0x2A: 0xABCD, 0x1F: 0x5454},
                )


class Dump(unittest.TestCase):
    def test_hwtest_two_alignments(self):
        text = "\n".join(
            [
                "00: 0001 0002 0003 0004 | 0005 0006 0007 0008",
                "10: 0011 0012 0013 0014 | 0015 0016 0017 0018",
            ]
        )
        with tempfile.TemporaryDirectory() as tmp:
            path = write(tmp, "bk0.txt", text)
            self.assertEqual(
                bkcheck.dump(path),
                {
                    "datasheet timing": {
                        0x00: 0x0001, 0x01: 0x0002, 0x02: 0x0003, 0x03: 0x0004,
                        0x10: 0x0011, 0x11: 0x0012, 0x12: 0x0013, 0x13: 0x0014,
                    },
                    "alternative timing": {
                        0x00: 0x0005, 0x01: 0x0006, 0x02: 0x0007, 0x03: 0x0008,
                        0x10: 0x0015, 0x11: 0x0016, 0x12: 0x0017, 0x13: 0x0018,
                    },
                },
            )

    def test_ferrite_dump_eight_registers(self):
        text = "bk0 30: BFF1 0000 0000 0000 0000 0000 0000 0000\n"
        with tempfile.TemporaryDirectory() as tmp:
            path = write(tmp, "bk0.txt", text)
            self.assertEqual(
                bkcheck.dump(path),
                {"Ferrite dump": {0x30: 0xBFF1, 0x31: 0, 0x32: 0, 0x33: 0,
                                  0x34: 0, 0x35: 0, 0x36: 0, 0x37: 0}},
            )


class Diff(unittest.TestCase):
    def test_two_ferrite_dumps(self):
        before = (
            "bk0 00: 0001 0002 0003 0004 0005 0006 0007 0008\n"
            "bk0 0B: 000A 0000 0000 0000 0000 0000 0000 0000\n"
        )
        after = (
            "bk0 00: 0001 0002 0003 0004 0005 0006 0007 00FF\n"
            "bk0 0B: 000B 0000 0000 0000 0000 0000 0000 0000\n"
        )
        with tempfile.TemporaryDirectory() as tmp:
            p1 = write(tmp, "before.txt", before)
            p2 = write(tmp, "after.txt", after)
            out = io.StringIO()
            with redirect_stdout(out):
                bkcheck.diff(p1, p2)
            lines = out.getvalue().splitlines()
            self.assertEqual(lines[0], f"{p1} vs {p2}: 2 of 16 registers differ")
            self.assertIn("  REG_07: 0008 -> 00FF", lines)
            self.assertIn("  REG_0B: 000A -> 000B  (status/RSSI, changes by itself)", lines)

    def test_two_hwtest_dumps(self):
        before = "00: 0001 0002 0003 0004 | 0001 0002 0003 0004\n"
        after = "00: 0001 0002 0003 0009 | 0001 0002 0003 0004\n"
        with tempfile.TemporaryDirectory() as tmp:
            p1 = write(tmp, "before.txt", before)
            p2 = write(tmp, "after.txt", after)
            out = io.StringIO()
            with redirect_stdout(out):
                bkcheck.diff(p1, p2)
            lines = out.getvalue().splitlines()
            self.assertEqual(lines[0], f"{p1} vs {p2}: 1 of 4 registers differ")
            self.assertIn("  REG_03: 0004 -> 0009", lines)


if __name__ == "__main__":
    unittest.main()
