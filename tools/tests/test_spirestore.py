"""tools/spirestore.py: ask, crc and main's sector restore, with a fake Link (no serial port).

    python3 -m unittest discover -s tools/tests -p 'test_spirestore.py'"""
import io
import os
import struct
import sys
import tempfile
import unittest
import zlib
from contextlib import redirect_stdout
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
import ferrite_link as fl  # noqa: E402
import spirestore  # noqa: E402

SECTOR = spirestore.SECTOR
DATA_READ, DATA_WRITE = fl.DATA_READ, fl.DATA_WRITE
BUSY = spirestore.BUSY


class FakeLink:
    """A Link that answers from a script, for ask() and crc()."""

    def __init__(self, responses=()):
        self.responses = list(responses)
        self.calls = []
        self.hello_name = None

    def hello(self, name=b""):
        self.hello_name = name

    def ask(self, ty, payload=b""):
        self.calls.append((ty, payload))
        return self.responses.pop(0)


class FlashLink(FakeLink):
    """A Link that behaves like the radio's SPI flash, for main()."""

    def __init__(self, sectors):
        super().__init__()
        self.sectors = {a: bytearray(s) for a, s in sectors.items()}

    def ask(self, ty, payload=b""):
        self.calls.append((ty, payload))
        if ty == DATA_READ:
            _, a, _ = struct.unpack("<BII", payload[:9])
            return 0, struct.pack("<I", zlib.crc32(self.sectors[a]))
        if ty == DATA_WRITE:
            kind, a = struct.unpack("<BI", payload[:5])
            if kind == 0:
                self.sectors[a] = bytearray(b"\xff" * SECTOR)
            else:
                off = a % SECTOR
                self.sectors[a - off][off:off + len(payload) - 5] = payload[5:]
            return 0, b""
        raise AssertionError(f"unexpected type {ty:#x}")


class Ask(unittest.TestCase):
    def test_returns_the_answer_on_ok(self):
        link = FakeLink([(0, b"rest")])
        self.assertEqual(spirestore.ask(link, DATA_READ, b"p"), b"rest")
        self.assertEqual(link.calls, [(DATA_READ, b"p")])

    def test_retries_while_busy(self):
        link = FakeLink([(BUSY, b""), (BUSY, b""), (0, b"ok")])
        with mock.patch("time.sleep"):
            self.assertEqual(spirestore.ask(link, DATA_WRITE, b""), b"ok")
        self.assertEqual(len(link.calls), 3)

    def test_exits_on_another_status(self):
        link = FakeLink([(len(fl.STATUS), b"")])
        with mock.patch("time.sleep"):
            with self.assertRaises(SystemExit):
                spirestore.ask(link, DATA_READ, b"")

    def test_exits_after_too_many_busy(self):
        link = FakeLink([(BUSY, b"")] * 2000)
        with mock.patch("time.sleep"):
            with self.assertRaises(SystemExit):
                spirestore.ask(link, DATA_READ, b"")
        self.assertEqual(len(link.calls), 2000)


class Crc(unittest.TestCase):
    def test_reads_a_sector_and_unpacks_the_crc(self):
        link = FakeLink([(0, struct.pack("<I", 0xDEADBEEF))])
        self.assertEqual(spirestore.crc(link, 0x1000), 0xDEADBEEF)
        self.assertEqual(link.calls, [(DATA_READ, struct.pack("<BII", 1, 0x1000, SECTOR))])


class Main(unittest.TestCase):
    def run_main(self, backup, a0, a1, sectors):
        link = FlashLink(sectors)
        fd, path = tempfile.mkstemp(suffix=".bin")
        with os.fdopen(fd, "wb") as f:
            f.write(backup)
        argv = ["spirestore.py", "/dev/fake", path, hex(a0), hex(a1)]
        try:
            with mock.patch.object(spirestore.sys, "argv", argv), \
                 mock.patch.object(spirestore, "Port", lambda spec: ("port", spec)), \
                 mock.patch.object(spirestore, "Link", lambda port: link), \
                 redirect_stdout(io.StringIO()) as out:
                spirestore.main()
        finally:
            os.unlink(path)
        return link, out.getvalue()

    def test_restores_only_the_sectors_that_differ(self):
        a0, a1 = 0x1000, 0x3000
        backup = bytearray(b"\xff" * a1)
        backup[a0:a0 + SECTOR] = b"backup-one".ljust(SECTOR, b"\xff")
        backup[0x2000:0x2000 + SECTOR] = b"same-sector".ljust(SECTOR, b"\xff")
        flash = {
            a0: b"flash-one".ljust(SECTOR, b"\xff"),
            0x2000: b"same-sector".ljust(SECTOR, b"\xff"),
        }
        link, out = self.run_main(bytes(backup), a0, a1, flash)

        self.assertEqual(link.hello_name, b"spirestore.py")
        self.assertEqual(bytes(link.sectors[a0]), bytes(backup[a0:a0 + SECTOR]))
        self.assertEqual(bytes(link.sectors[0x2000]), b"same-sector".ljust(SECTOR, b"\xff"))
        self.assertIn("1 sectors restored, 1 already right", out)

        reads = [p for ty, p in link.calls if ty == DATA_READ]
        writes = [p for ty, p in link.calls if ty == DATA_WRITE]
        self.assertEqual([struct.unpack("<BII", p)[1] for p in reads].count(a0), 2)   # before and after
        self.assertEqual([struct.unpack("<BII", p)[1] for p in reads].count(0x2000), 1)
        self.assertTrue(all(struct.unpack("<BI", p[:5])[1] != 0x2000 for p in writes))   # the matching sector is skipped
        self.assertTrue(any(struct.unpack("<BI", p[:5])[0] == 0 for p in writes))        # erase
        self.assertTrue(any(struct.unpack("<BI", p[:5])[0] == 1 for p in writes))        # program

    def test_rejects_unaligned_addresses(self):
        with mock.patch.object(spirestore.sys, "argv", ["spirestore.py", "/dev/fake", "x", "0x1001", "0x2000"]):
            with self.assertRaises(AssertionError):
                spirestore.main()


if __name__ == "__main__":
    unittest.main()
