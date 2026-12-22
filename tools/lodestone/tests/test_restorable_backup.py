"""Stock recovery verifies all evidence using only synthetic reader dumps."""

import hashlib
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
import zlib

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
import btf  # noqa: E402
import restorable_backup as recovery  # noqa: E402


def image(size, seed):
    data = bytearray((i * 37 + seed) & 0xFF for i in range(size))
    struct.pack_into("<II", data, 0, 0x20016000, btf.APP_BASE + 0x801)
    for off in (btf.MODEL_OFF, btf.MODEL_OFF_BOOT):
        data[off:off + len(btf.MODEL_TAG)] = btf.MODEL_TAG
    return data


class Recovery(unittest.TestCase):
    def setUp(self):
        files = tempfile.TemporaryDirectory()
        self.addCleanup(files.cleanup)
        self.root = Path(files.name)
        self.stock_path = self.root / "vendor.BTF"
        self.reader_path = self.root / "reader.BTF"
        self.stock = image(0x3000 - 137, 11)
        about = b"Ver1.00\x00Ver0.27\x00Hardware:\x00"
        self.stock[0x2200:0x2200 + len(about)] = about
        self.reader = image(0xC00, 19)
        self.reader[0x850:0x850 + len(recovery.READER_MARK)] = recovery.READER_MARK
        self.stock_path.write_bytes(btf.pack(self.stock, key=b"test BTF key 123", pad=False))
        self.reader_path.write_bytes(btf.pack(self.reader))
        recovery.record_reader_build(self.reader_path)
        self.mcu = bytearray(b"\xff" * recovery.MCU_BYTES)
        self.mcu[:recovery.APP_OFFSET] = b"\xa5" * recovery.APP_OFFSET
        base = recovery.APP_OFFSET
        self.mcu[base:base + len(self.stock)] = self.stock
        self.mcu[base:base + 2 * recovery.ERASE_PAGE] = b"\xff" * (2 * recovery.ERASE_PAGE)
        self.mcu[base:base + len(self.reader)] = self.reader
        self.marker_off = btf.MARKER_ADDR - recovery.MCU_BASE
        self.icons_off = btf.ICONS_ADDR - recovery.MCU_BASE
        self.mcu[self.marker_off:self.marker_off + btf.MARKER_LEN] = b"UV85" + b"\xff" * 12
        self.mcu[self.icons_off:self.icons_off + btf.ICONS_LEN] = bytes(btf.ICONS_LEN)
        self.mcu[-1] = 0xC8
        self.cal = bytes(range(256)) * 16
        self.spi = bytearray(b"\xff" * (4 << 20))
        self.spi[0xF000:0x10000] = self.cal
        self.capture()

    def capture(self):
        blobs = {
            "flash.bin": self.spi,
            "calibration.bin": self.cal,
            "marker.bin": self.mcu[self.marker_off:self.marker_off + btf.MARKER_LEN],
            "icons.bin": self.mcu[self.icons_off:self.icons_off + btf.ICONS_LEN],
            "stock-mcu.bin": self.mcu,
        }
        for name, value in blobs.items():
            (self.root / name).write_bytes(value)
        spi_crc = f"{zlib.crc32(self.spi):08X}"
        manifest = {
            "format": "lodestone-backup",
            "radio": {
                "sys": {"mcu_flash_kb": 1024, "mcu_idcode": "70050344",
                        "mcu_uid": "3F2A91C07D44012389ABCDEF"},
                "spi_flash": {"size_kb": len(self.spi) // 1024, "cal_sum": sum(self.cal)},
            },
            "files": {name: {"bytes": len(blob), "sha256": hashlib.sha256(blob).hexdigest()}
                      for name, blob in blobs.items()},
            "checks": {"spi_flashcrc": {"match": True, "radio": spi_crc, "file": spi_crc},
                       "mcu_read_twice": True,
                       "marker_read_twice": True},
        }
        (self.root / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")

    def create(self):
        return recovery.create_backup(self.root, self.stock_path, self.reader_path)

    def test_stock_bytes_and_captured_tail_restore_exactly(self):
        self.assertNotEqual(self.stock_path.stat().st_size % btf.BLOCK, 0)
        recovery.validate_pair(self.stock_path, self.reader_path)
        restore = self.create()
        source = btf.unpack(restore.read_bytes())[0]
        self.assertEqual(len(source), btf.BOOT_MAX)
        self.assertEqual(source[:len(self.stock)], bytes(self.stock))
        start = recovery.APP_OFFSET + len(self.stock)
        self.assertEqual(source[len(self.stock):], bytes(self.mcu[start:]))
        self.assertEqual(source[-1], self.mcu[-1])
        self.assertEqual((self.root / recovery.STOCK_NAME).read_bytes(), self.stock_path.read_bytes())
        self.assertEqual(recovery.verify_backup(self.root), [])
        self.assertEqual(self.create(), restore)
        self.assertEqual((self.root / "calibration.bin").read_bytes(), self.cal)

    def test_version_record_and_legacy_recovery(self):
        path = self.create()
        manifest = self.root / recovery.MANIFEST_NAME
        record = json.loads(manifest.read_text())
        self.assertEqual(record["stock_software_version"], "0.27")
        self.assertEqual(record["version"], 2)
        record["stock_software_version"] = "9.99"
        manifest.write_text(json.dumps(record))
        self.assertTrue(recovery.verify_backup(self.root))
        del record["stock_software_version"]
        record["version"] = 1
        manifest.write_text(json.dumps(record))
        self.assertEqual(recovery.restore_path(self.root), path)

    def test_reader_build_record_checks_exact_bytes_and_checkout(self):
        self.assertEqual(recovery.validate_pair(self.stock_path, self.reader_path), "0.27")
        reader = bytearray(self.reader_path.read_bytes())
        reader[-1] ^= 1
        with self.assertRaisesRegex(recovery.BackupError, "SHA-256"):
            recovery.validate_pair(self.stock_path, self.reader_path, reader_bytes=reader)
        record = Path(f"{self.reader_path}.reader.json")
        pin = json.loads(record.read_text())
        pin["source_commit"] = "0" * 40
        record.write_text(json.dumps(pin))
        with self.assertRaisesRegex(recovery.BackupError, "source revision"):
            recovery.validate_pair(self.stock_path, self.reader_path)

    def test_mismatch_in_final_stock_byte_refuses_bundle(self):
        self.mcu[recovery.APP_OFFSET + len(self.stock) - 1] ^= 1
        self.capture()
        with self.assertRaisesRegex(recovery.BackupError, "untouched MCU application"):
            self.create()
        self.assertFalse((self.root / recovery.MANIFEST_NAME).exists())

    def test_only_matching_reader_is_admitted(self):
        self.mcu[recovery.APP_OFFSET + 0x880] ^= 1
        self.capture()
        with self.assertRaisesRegex(recovery.BackupError, "selected reader"):
            self.create()

    def test_reader_padding_must_match_reported_erase_span(self):
        self.mcu[recovery.APP_OFFSET + len(self.reader)] = 0
        self.capture()
        with self.assertRaisesRegex(recovery.BackupError, "final erased page"):
            self.create()

    def test_inadequate_stock_tail_fails_before_reader_write(self):
        truncated = btf.pack(self.stock[:0x1000])
        self.stock_path.write_bytes(truncated)
        with self.assertRaisesRegex(recovery.BackupError, "adequate non-erased span"):
            recovery.validate_pair(self.stock_path, self.reader_path)

    def test_calibration_and_pending_update_refused(self):
        self.cal = bytes(4096)
        self.spi[0xF000:0x10000] = self.cal
        self.capture()
        with self.assertRaisesRegex(recovery.BackupError, "calibration"):
            self.create()
        self.cal = b"\x41" * 4096
        self.spi[0xF000:0x10000] = self.cal
        self.spi[0x300000:0x300002] = b"\xa5\x5a"
        self.capture()
        with self.assertRaisesRegex(recovery.BackupError, "pending stock firmware"):
            self.create()

    def test_reader_geometry_and_radio_crc_are_verified(self):
        manifest_path = self.root / "manifest.json"
        manifest = json.loads(manifest_path.read_text())
        manifest["radio"]["sys"]["mcu_flash_kb"] = 512
        manifest_path.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(recovery.BackupError, "complete 1 MiB MCU dump"):
            self.create()
        manifest["radio"]["sys"]["mcu_flash_kb"] = 1024
        manifest["checks"]["spi_flashcrc"]["radio"] = "00000000"
        manifest_path.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(recovery.BackupError, "SPI CRC does not match"):
            self.create()

    def test_tampering_either_dump_or_recovery_file_refuses(self):
        result = self.create()
        clean = result.read_bytes()
        result.write_bytes(clean[:-1] + bytes([clean[-1] ^ 1]))
        self.assertIn("verified inputs", recovery.verify_backup(self.root)[0])
        result.write_bytes(clean)
        (self.root / "marker.bin").write_bytes(b"\xff" * btf.MARKER_LEN)
        self.assertIn("SHA-256", recovery.verify_backup(self.root)[0])
