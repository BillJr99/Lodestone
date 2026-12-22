"""backup.py against a fake reader (fake_reader.py): no radio, no serial port.

    python3 -m unittest discover -s tools/lodestone/tests"""
import json
import os
import sys
import tempfile
import unittest
import zlib

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
import backup  # noqa: E402
import fake_reader  # noqa: E402

FAST = backup.Timing(scale=0.02)


def quiet(*_):
    pass


def read(path):
    with open(path, "rb") as f:
        return f.read()


class Protocol(unittest.TestCase):
    """The vectors crates/ferrite-core/src/reader.rs's own tests check, on the host side."""

    def test_crc32_is_zlibs_and_continues(self):
        self.assertEqual(backup.crc32(b"123456789"), 0xCBF43926)
        self.assertEqual(backup.crc32(b""), 0)
        data = bytes((i * 31 + 7) & 0xFF for i in range(10_000))
        c = 0
        for i in range(0, len(data), 256):
            c = backup.crc32(data[i:i + 256], c)
        self.assertEqual(c, backup.crc32(data))

    def test_frames_match_fdump_h(self):
        h = backup.header(backup.TYPE_BLOCK, 0x00123456, 0x1000)
        self.assertEqual(h, bytes([ord("F"), ord("D"), ord("B"), 0, 0x56, 0x34, 0x12, 0x00, 0x00, 0x10]))
        self.assertEqual(backup.frame_crc(h, b"\x01\x02\x03"), backup.crc32(h + b"\x01\x02\x03").to_bytes(4, "little"))
        e = backup.end_payload(0, 0x400000, 0xDEADBEEF, 3)
        self.assertEqual(e, bytes([0, 0, 0, 0, 0, 0, 0x40, 0, 0xEF, 0xBE, 0xAD, 0xDE, 3, 0, 0, 0]))
        self.assertEqual(backup.header(backup.TYPE_END, 0, 16), b"FDE\x00\x00\x00\x00\x00\x10\x00")

    def test_answer_lines(self):
        s = backup.parse_sys("Ferrite reader v0.1.0  clock 120 MHz  mcu idcode 70050344  flash 1024 KB  "
                             "uid 3F2A91C07D44012389ABCDEF\r\n")
        self.assertEqual((s["mcu_flash_kb"], s["mcu_uid"]), (1024, "3F2A91C07D44012389ABCDEF"))
        f = backup.parse_flash("flash id EF4016 (Winbond, 4096 KB) status 00 uid A0010203040506FF  "
                               "cal sector sum 00001234\r\n")
        self.assertEqual((f["jedec"], f["size_kb"], f["cal_sum"], f["cal_blank"]), ("EF4016", 4096, 0x1234, False))
        self.assertTrue(backup.parse_flash("flash id 5E4016 (Zbit, 4096 KB) status 1C uid A0010203040506FF  "
                                           "cal sector sum 00001234 (blank)\r\n")["cal_blank"])
        self.assertTrue(backup.FLASHCRC_RE.search("flash crc32 1A2B3C4D over 4096 KB, 52 s (read + CRC 1024 KB/s)"))
        self.assertTrue(backup.READY_RE.search("fdump 000000 400000 500000 ready, clock 120 MHz"))
        self.assertTrue(backup.END_RE.search("\r\nfdump end crc32 CBF43926, 9 bytes in 1 blocks, 0 resends, 12 ms\r\n"))
        self.assertTrue(backup.STOPPED_RE.search("fdump stopped at 001000: cancelled by the host; back to 115200 baud"))
        m = b"UV85" + b"\xFF" * 12
        self.assertEqual(backup.parse_mdump("80F0000:55563835FFFFFFFFFFFFFFFFFFFFFFFF*0C\r\ndump: end\r\n",
                                            0x080F0000, 16), m)
        with self.assertRaises(backup.BackupError):    # a wrong byte sum
            backup.parse_mdump("80F0000:55563835FFFFFFFFFFFFFFFFFFFFFFFF*0D\r\ndump: end\r\n", 0x080F0000, 16)
        with self.assertRaises(backup.BackupError):    # the refusal outside the main flash
            backup.parse_mdump("mdump: 0x08000000-0x080FFFFF only\r\n", 0x08100000, 1)

    def test_only_reads_are_ever_sent(self):
        r = backup.Reader(fake_reader.FakeReader(), FAST, quiet)
        for bad in (b"write 0 0\r", b"reboot\r", b"off\r", b"tune 1 1 1\r", b"erase\r", b"sys\rwrite\r", b"sys"):
            with self.assertRaises(backup.ReadOnlyViolation):
                r._write(bad)
        r.dumping = True
        for bad in (b"sys\r", b"\x00", b"FDS1FDS1"):
            with self.assertRaises(backup.ReadOnlyViolation):
                r._write(bad)
        for word in backup.FORBIDDEN_WORDS:
            self.assertNotIn(word, backup.READ_ONLY_COMMANDS)


class Backup(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="lodestone-backup-test-")
        self.out = os.path.join(self.tmp, "radio")

    def run_fake(self, fake, **kw):
        return backup.run_backup(fake, self.out, timing=FAST, log=quiet, **kw)

    def check_sent(self, fake):
        for line in fake.sent:
            self.assertIn(line.split()[0] if line.split() else "", backup.READ_ONLY_COMMANDS, line)

    def test_a_whole_backup(self):
        fake = fake_reader.FakeReader()
        m = self.run_fake(fake)
        self.check_sent(fake)
        files = sorted(os.listdir(self.out))
        self.assertEqual(files, ["calibration.bin", "flash.bin", "icons.bin", "manifest.json", "marker.bin",
                                 "stock-mcu.bin"])
        rd = lambda n: read(os.path.join(self.out, n))  # noqa: E731
        self.assertEqual(rd("flash.bin"), fake.spi)
        self.assertEqual(rd("stock-mcu.bin"), fake.mcu)
        self.assertEqual(rd("marker.bin"), b"UV85" + b"\xFF" * 12)
        self.assertEqual(rd("icons.bin"), fake.mcu[0x80000:0x80000 + backup.ICONS_LEN])
        self.assertEqual(rd("calibration.bin"), fake.spi[0xF000:0x10000])
        with open(os.path.join(self.out, "manifest.json")) as f:
            disk = json.load(f)
        self.assertEqual(disk["format"], "lodestone-backup")
        self.assertEqual(disk["radio"]["sys"]["mcu_uid"], "3F2A91C07D44012389ABCDEF")
        self.assertEqual(disk["checks"]["spi_flashcrc"]["radio"], f"{zlib.crc32(fake.spi):08X}")
        self.assertTrue(disk["checks"]["icons_plausible"])
        self.assertEqual(disk["checks"]["flash_py_check_backup"], "ok")
        self.assertEqual(disk["files"]["flash.bin"]["bytes"], 4 << 20)
        self.assertEqual(m["files"], disk["files"])
        self.assertFalse(os.path.exists(self.out + ".partial"))
        # Two reads of every MCU range, and the marker read on its own twice.
        self.assertTrue(all(v == 2 for v in fake.mdumps.values()))

    def test_raw_fdump_and_a_second_read(self):
        fake = fake_reader.FakeReader()
        self.run_fake(fake, raw=True, spi_twice=True)
        self.assertEqual(read(os.path.join(self.out, "flash.bin")), fake.spi)
        self.assertEqual(sum(1 for line in fake.sent if line.startswith("fdump ")), 2)

    def test_a_crc_mismatch_on_the_cable_is_read_again(self):
        fake = fake_reader.FakeReader(corrupt={1, 5})
        m = self.run_fake(fake, raw=True)
        self.assertEqual(read(os.path.join(self.out, "flash.bin")), fake.spi)
        self.assertEqual(m["checks"]["spi_dumps"][0]["host_resends"], 2)
        self.assertEqual(m["checks"]["spi_dumps"][0]["radio_resends"], 2)

    def test_a_short_frame_is_read_again(self):
        fake = fake_reader.FakeReader(short={0, 3})
        self.run_fake(fake)
        self.assertEqual(read(os.path.join(self.out, "flash.bin")), fake.spi)

    def test_flashcrc_mismatch_fails(self):
        with self.assertRaisesRegex(backup.BackupError, "CRC mismatch: flashcrc"):
            self.run_fake(fake_reader.FakeReader(flashcrc_wrong=True))
        self.assertFalse(os.path.exists(self.out))
        self.assertTrue(os.path.isdir(self.out + ".partial"))

    def test_end_frame_crc_mismatch_fails(self):
        with self.assertRaisesRegex(backup.BackupError, "CRC mismatch"):
            self.run_fake(fake_reader.FakeReader(end_crc_wrong=True))
        self.assertFalse(os.path.exists(self.out))

    def test_mcu_reads_that_differ_fail(self):
        with self.assertRaisesRegex(backup.BackupError, "read differently twice"):
            self.run_fake(fake_reader.FakeReader(mcu_flaky=True))
        self.assertFalse(os.path.exists(self.out))

    def test_a_short_mdump_is_read_again(self):
        fake = fake_reader.FakeReader(mdump_short=True)
        self.run_fake(fake)
        self.assertEqual(read(os.path.join(self.out, "stock-mcu.bin")), fake.mcu)

    def test_a_short_mdump_is_a_short_read(self):
        with self.assertRaisesRegex(backup.BackupError, "short read"):
            backup.parse_mdump("80F0000:55563835*18\r\ndump: end\r\n", 0x080F0000, 16)
        with self.assertRaisesRegex(backup.BackupError, "short read"):
            backup.parse_mdump("80F0000:55563835FFFFFFFFFFFFFFFFFFFFFFFF*0C\r\n", 0x080F0000, 16)

    def test_never_overwrites(self):
        os.makedirs(self.out)
        with self.assertRaisesRegex(backup.BackupError, "already exists"):
            self.run_fake(fake_reader.FakeReader())
        self.assertEqual(os.listdir(self.out), [])

    def test_never_inside_the_repository(self):
        with self.assertRaisesRegex(backup.BackupError, "inside this repository"):
            backup.run_backup(fake_reader.FakeReader(), os.path.join(backup.REPO, "backups-test"), timing=FAST,
                              log=quiet)
        self.assertFalse(os.path.exists(os.path.join(backup.REPO, "backups-test.partial")))

    def test_other_firmware_is_refused(self):
        fake = fake_reader.FakeReader(not_reader=True)
        with self.assertRaisesRegex(backup.BackupError, "not as the reader image"):
            self.run_fake(fake)
        self.assertEqual([line for line in fake.sent if line], ["help"])

    def test_steps(self):
        t = backup.steps_text("X")
        for want in ("tools/mkbtf.sh reader", "flash.py PORT target/ferrite-reader.btf", "backup.py PORT X",
                     "Radtel", "flash-with-stock-patch.sh"):
            self.assertIn(want, t)
        self.assertEqual(backup.main(["--steps"]), 0)


if __name__ == "__main__":
    unittest.main()
