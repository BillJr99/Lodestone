"""Synthetic files for the tests: a Ferrite-like image, a backup folder, a stock-like file with fake SSB records.
Nothing here comes from a radio or from stock firmware: the "patch" is 8-byte records that start with 0x15 or 0x16
and carry a counter, which is all tools/ssbpatch.py looks for."""
import hashlib
import json
import os
import struct
import sys
import zlib

TOOLS = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, TOOLS)
import btf  # noqa: E402

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import restorable_backup  # noqa: E402


def image(mark=b"Ferrite terminal", size=0x8000):
    img = bytearray(b"\x00" * size)
    img[0:8] = struct.pack("<II", 0x20018000, btf.APP_BASE + 0x801)
    img[btf.MODEL_OFF:btf.MODEL_OFF + 12] = btf.MODEL_TAG
    img[btf.MODEL_OFF_BOOT:btf.MODEL_OFF_BOOT + 12] = btf.MODEL_TAG
    img[0x1000:0x1000 + len(mark)] = mark
    return bytes(img)


def fake_ssb_records(n=600):
    """n fake 8-byte records: 0x15 starts a block every 100 records, 0x16 continues it."""
    out = bytearray()
    for i in range(n):
        out += bytes([0x15 if i % 100 == 0 else 0x16]) + struct.pack("<I", i) + b"\x01\x02\x03"
    return bytes(out)


def stock_btf(path, records=600):
    """A stock-like .BTF (a non-zero key, as Radtel's files have): an image with the fake records inside."""
    img = bytearray(image(mark=b"stock-like test image", size=0x10000))
    about = b"Ver1.00\x00Ver0.29\x00Hardware:\x00"
    img[0x3000:0x3000 + len(about)] = about
    rec = fake_ssb_records(records)
    img[0x4000:0x4000 + len(rec)] = rec
    data = btf.pack(bytes(img), key=bytes(range(1, 17)))
    with open(path, "wb") as f:
        f.write(data)
    return rec


def backup_folder(d, stock=None, reader=None):
    """A backup folder as tools/lodestone/backup.py writes it, with synthetic contents."""
    os.makedirs(d)
    spi = bytearray(b"\xFF" * (4 << 20))
    spi[0xF000:0x10000] = bytes((i * 7 + 3) & 0xFF for i in range(0x1000))
    tiles = bytes([0x41, 0x08] * (btf.ICONS_LEN // 2))
    marker = b"UV85" + b"\xFF" * 12
    if stock is None:
        stock = os.path.join(d, "source.BTF")
        stock_btf(stock)
    if reader is None:
        reader = os.path.join(d, "reader-image.BTF")
        with open(reader, "wb") as f:
            f.write(btf.pack(image(restorable_backup.READER_MARK, size=0x2000)))
    restorable_backup.record_reader_build(reader)
    with open(stock, "rb") as f:
        stock_image, _ = btf.unpack(f.read())
    with open(reader, "rb") as f:
        reader_image, _ = btf.unpack(f.read())
    mcu = bytearray(b"\xff" * (1 << 20))
    app = btf.APP_BASE - 0x08000000
    mcu[app:app + len(stock_image)] = stock_image
    mcu[app:app + len(reader_image)] = reader_image
    icons_at = btf.ICONS_ADDR - 0x08000000
    marker_at = btf.MARKER_ADDR - 0x08000000
    mcu[icons_at:icons_at + len(tiles)] = tiles
    mcu[marker_at:marker_at + len(marker)] = marker
    files = {"flash.bin": bytes(spi), "marker.bin": marker, "icons.bin": tiles,
             "calibration.bin": bytes(spi[0xF000:0x10000]), "stock-mcu.bin": bytes(mcu)}
    for n, b in files.items():
        with open(os.path.join(d, n), "wb") as f:
            f.write(b)
    crc = f"{zlib.crc32(spi):08X}"
    manifest = {"format": "lodestone-backup", "version": 1,
                "files": {n: {"bytes": len(b), "sha256": hashlib.sha256(b).hexdigest()} for n, b in files.items()},
                "checks": {"spi_flashcrc": {"match": True, "radio": crc, "file": crc},
                           "mcu_read_twice": True, "marker_read_twice": True},
                "radio": {"sys": {"mcu_idcode": "70050344", "mcu_flash_kb": 1024,
                                  "mcu_uid": "1234567890ABCDEF01234567"},
                          "spi_flash": {"size_kb": len(spi) // 1024, "cal_sum": sum(files["calibration.bin"])}},
                "warnings": []}
    with open(os.path.join(d, "manifest.json"), "w") as f:
        json.dump(manifest, f)
    restorable_backup.create_backup(d, stock, reader)
    return d
