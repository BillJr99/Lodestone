"""Exercise the real flash CLI and recovery bundle through a simulated bootloader."""

import contextlib
import io
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

import synthetic
import btf
import flash


class FlashRestore(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(synthetic.backup_folder(Path(temp.name) / "backup"))
        self.image = self.folder / "stock-restore.BTF"
        self.raw = self.folder / "flash.bin"

    def run_cli(self, image, *opts):
        with patch.object(sys, "argv", ["flash.py", "FAKE", str(image), *map(str, opts)]):
            with contextlib.redirect_stdout(io.StringIO()):
                flash.main()

    def in_limit_image(self):
        path = self.folder / "ferrite.BTF"
        path.write_bytes(btf.pack(synthetic.image(size=0x8000)))
        return path

    def test_invalid_or_missing_bundle_cannot_open_serial(self):
        with patch.object(flash, "resolve_cable") as resolve:
            with self.assertRaisesRegex(SystemExit, "exceeds the 970,752-byte limit"):
                self.run_cli(self.image)
            with self.assertRaisesRegex(SystemExit, "verified recovery bundle is required"):
                self.run_cli(self.in_limit_image())
            with self.assertRaisesRegex(SystemExit, "verified stock-restore.BTF"):
                self.run_cli(self.folder / "stock-original.BTF", "--backup", self.raw)
            with self.raw.open("r+b") as raw:
                raw.seek(0xF000)
                raw.write(b"TEST")
            with self.assertRaisesRegex(SystemExit, "invalid recovery bundle"):
                self.run_cli(self.image, "--backup", self.raw)
        resolve.assert_not_called()

    def test_reader_requires_confirmed_version_and_pinned_bytes_before_serial(self):
        reader = self.folder / "reader-image.BTF"
        stock = self.folder / "source.BTF"
        with patch.object(flash, "resolve_cable") as resolve:
            self.run_cli(reader, "--dry-run", "--stock-btf", stock)
            with self.assertRaisesRegex(SystemExit, "confirmed radio version"):
                self.run_cli(reader, "--stock-btf", stock)
            with self.assertRaisesRegex(SystemExit, "confirmed radio version"):
                self.run_cli(reader, "--stock-btf", stock, "--stock-version", "0.28")
            self.run_cli(reader, "--dry-run", "--stock-btf", stock, "--stock-version", "Ver0.29")
            raw = bytearray(reader.read_bytes())
            raw[-1] ^= 1
            reader.write_bytes(raw)
            with self.assertRaisesRegex(SystemExit, "reader SHA-256"):
                self.run_cli(reader, "--stock-btf", stock, "--stock-version", "0.29")
        resolve.assert_not_called()

    def test_retry_restores_exact_application_and_leaves_spi_alone(self):
        packed = self.image.read_bytes()
        stock, keyblock = btf.unpack(packed)
        # The verified recovery image has a zero key. Sequence 1 supplies it to the bootloader.
        self.assertEqual(keyblock[:16], bytes(16))
        base = btf.APP_BASE - 0x08000000
        bootloader = bytes([0x6C]) * base
        mcu = bytearray(bootloader + bytes([0x22]) * len(stock))
        spi = bytearray(self.raw.read_bytes())
        original_spi = bytes(spi)
        data_seen = []
        started = []
        ended = []
        missing = {11}

        def command(port, cmd, seq=0, payload=b"", **options):
            if cmd == flash.CMD_HELLO:
                started.append(cmd)
            if cmd == flash.CMD_DATA:
                data_seen.append(seq)
                if seq in missing:
                    return None
                if seq != 1:
                    offset = base + max(0, seq - 1) * btf.BLOCK
                    mcu[offset:offset + btf.BLOCK] = payload
            if cmd == flash.CMD_END:
                ended.append(cmd)
            return flash.ACK

        serial = MagicMock()
        with (patch.dict(sys.modules, {"serial": serial}),
              patch.object(flash, "resolve_cable", return_value="FAKE"),
              patch.object(flash, "enter_bootloader", return_value=True),
              patch.object(flash, "command", side_effect=command),
              patch.object(flash, "write_spi") as write_spi):
            with self.assertRaisesRegex(SystemExit, "Re-enter the stock bootloader"):
                self.run_cli(self.image, "--backup", self.raw)
            self.assertEqual(data_seen, list(range(12)))
            self.assertFalse(ended)
            self.assertNotEqual(mcu[base:], stock)
            missing.clear()
            data_seen.clear()
            self.run_cli(self.image, "--backup", self.raw)
            write_spi.assert_not_called()
        self.assertEqual(len(started), 2)
        self.assertEqual(len(ended), 1)
        self.assertEqual(data_seen, list(range(len(packed) // btf.BLOCK)))
        self.assertEqual(mcu[:base], bootloader)
        self.assertEqual(mcu[base:], stock)
        self.assertEqual(spi, original_spi)
