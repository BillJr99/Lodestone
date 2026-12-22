"""Build and verify a stock recovery image from a reader backup and vendor BTF.

The bootloader installs the reader at the application base before the reader
can dump anything. Only the overwritten pages come from the vendor image.
The remaining MCU application window is preserved byte for byte from the dump.
"""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zlib

import btf

MCU_BASE = 0x08000000
MCU_BYTES = 1 << 20
APP_OFFSET = btf.APP_BASE - MCU_BASE
ERASE_PAGE = 0x800
READER_LIMIT = 0x08040000 - btf.APP_BASE
READER_MARK = b"fdump <addr> <len>"
NON_STOCK_MARKS = (
    READER_MARK, b"Ferrite restorer: BACK13", b"Ferrite terminal", b"Lodestone terminal",
)
STOCK_NAME = "stock-original.BTF"
READER_NAME = "stock-reader.BTF"
RESTORE_NAME = "stock-restore.BTF"
MANIFEST_NAME = "stock-restore.json"
DUMP_NAME = "stock-mcu.bin"
BACKUP_NAMES = ("flash.bin", "marker.bin", "icons.bin", DUMP_NAME, "calibration.bin")


class BackupError(ValueError):
    """The files do not establish a usable recovery image."""


def _record(data):
    return {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}


def _decode(raw, label, limit, *, whole_blocks=True):
    if whole_blocks and len(raw) % btf.BLOCK:
        raise BackupError(f"{label}: expected complete BTF blocks")
    try:
        image, _ = btf.unpack(raw)
    except ValueError as exc:
        raise BackupError(f"{label}: {exc}") from exc
    problems = btf.check_image(image, limit)
    if problems:
        raise BackupError(f"{label}: " + "; ".join(problems))
    return image


def _stock_image(raw):
    # Radtel stock files can end partway through the last plain wire block.
    image = _decode(raw, "stock firmware", btf.BOOT_MAX, whole_blocks=False)
    if any(mark in image for mark in NON_STOCK_MARKS):
        raise BackupError("stock firmware: this is a Lodestone/Ferrite image, not a stock update")
    return image


def _stock_version(image):
    # Radtel's About data pairs its hardware version with the software version.
    matches = re.findall(rb"Ver[0-9]+\.[0-9]+\x00Ver([0-9]+\.[0-9]+)\x00Hardware:\x00", image)
    if len(matches) != 1:
        raise BackupError("cannot identify a unique embedded stock software version")
    return matches[0].decode("ascii")


def confirm_stock_version(version, observed):
    if re.sub(r"^(?:ver|v)", "", observed.strip(), flags=re.I) != version:
        raise BackupError(f"stock BTF software version {version} does not match the confirmed radio version")


def source_commit():
    root = Path(__file__).resolve().parents[2]
    packaged = root / "READER-SOURCE-COMMIT.txt"
    if (root / ".git").exists():
        try:
            commit = subprocess.check_output(["git", "-C", str(root), "rev-parse", "HEAD"], text=True).strip()
        except (OSError, subprocess.CalledProcessError) as exc:
            raise BackupError("cannot identify the checkout that built the reader") from exc
    elif packaged.is_file():
        commit = packaged.read_text(encoding="ascii").strip()
    else:
        raise BackupError("cannot identify the reader source revision; use a checkout or the release tools")
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise BackupError("invalid reader source revision")
    return commit


def _reader_pin(path):
    return Path(f"{path}.reader.json")


def record_reader_build(path):
    raw = Path(path).read_bytes()
    pin = {"sha256": _record(raw)["sha256"], "source_commit": source_commit()}
    _reader_pin(path).write_text(json.dumps(pin) + "\n", encoding="ascii")


def verify_reader_build(path, raw):
    try:
        pin = json.loads(_reader_pin(path).read_text(encoding="ascii"))
    except (OSError, ValueError) as exc:
        raise BackupError("missing or invalid reader build record; run tools/mkbtf.sh reader") from exc
    if pin != {"sha256": _record(raw)["sha256"], "source_commit": source_commit()}:
        raise BackupError("reader SHA-256 or source revision does not match its build record; rebuild the reader")


def validate_stock(stock_btf):
    """Validate a candidate before writing the reader. Matching needs the later dump."""
    _stock_image(Path(stock_btf).read_bytes())


def _capture(directory):
    original_manifest = (directory / "manifest.json").read_bytes()
    manifest = json.loads(original_manifest)
    if not isinstance(manifest, dict) or manifest.get("format") != "lodestone-backup":
        raise BackupError("invalid reader backup manifest")
    declared, checks = manifest.get("files"), manifest.get("checks")
    if not isinstance(declared, dict) or not isinstance(checks, dict):
        raise BackupError("invalid file or check records in reader backup manifest")
    crc = checks.get("spi_flashcrc")
    if (checks.get("mcu_read_twice") is not True or checks.get("marker_read_twice") is not True
            or not isinstance(crc, dict) or crc.get("match") is not True):
        raise BackupError("reader manifest needs passed SPI CRC, MCU and marker double reads")
    data = {"manifest.json": original_manifest}
    for name in BACKUP_NAMES:
        blob = (directory / name).read_bytes()
        info = declared.get(name)
        if not isinstance(info, dict) or any(info.get(k) != v for k, v in _record(blob).items()):
            raise BackupError(f"{name}: size or SHA-256 differs from the reader manifest")
        data[name] = blob

    mcu, spi = data[DUMP_NAME], data["flash.bin"]
    radio = manifest.get("radio")
    if not isinstance(radio, dict):
        raise BackupError("reader manifest does not record the radio identity")
    mcu_info, spi_info = radio.get("sys"), radio.get("spi_flash")
    if (not isinstance(mcu_info, dict) or mcu_info.get("mcu_flash_kb") != MCU_BYTES // 1024
            or len(mcu) != MCU_BYTES
            or not re.fullmatch(r"[0-9a-fA-F]{8}", str(mcu_info.get("mcu_idcode")))
            or not re.fullmatch(r"[0-9a-fA-F]{24}", str(mcu_info.get("mcu_uid")))):
        raise BackupError("reader manifest does not identify a complete 1 MiB MCU dump")
    if (not isinstance(spi_info, dict) or len(spi) not in (2 << 20, 4 << 20, 8 << 20)
            or spi_info.get("size_kb") != len(spi) // 1024):
        raise BackupError("reader dump has an unsupported or mismatched external flash size")
    spi_crc = f"{zlib.crc32(spi):08X}"
    if crc.get("radio") != spi_crc or crc.get("file") != spi_crc:
        raise BackupError("SPI CRC does not match the radio and host readback records")
    cal = spi[0xF000:0x10000]
    if (data["calibration.bin"] != cal or cal in (bytes(len(cal)), b"\xff" * len(cal))
            or spi_info.get("cal_sum") != sum(cal)):
        raise BackupError("calibration is missing, blank, or differs from the SPI flash backup")
    if spi[0x300000:0x300002] in (b"\x5a\xa5", b"\xa5\x5a"):
        raise BackupError("SPI backup contains a pending stock firmware update")
    marker_off = btf.MARKER_ADDR - MCU_BASE
    icons_off = btf.ICONS_ADDR - MCU_BASE
    if data["marker.bin"] != mcu[marker_off:marker_off + btf.MARKER_LEN]:
        raise BackupError("marker bytes differ from the MCU dump")
    if data["icons.bin"] != mcu[icons_off:icons_off + btf.ICONS_LEN]:
        raise BackupError("icon bytes differ from the MCU dump")
    return data


def _pair(raw_stock, raw_reader):
    stock = _stock_image(raw_stock)
    reader = _decode(raw_reader, "backup reader", READER_LIMIT)
    if READER_MARK not in reader or any(mark in reader for mark in NON_STOCK_MARKS[1:]):
        raise BackupError("reader BTF is not the supported backup reader image")
    overwritten = (len(reader) + ERASE_PAGE - 1) // ERASE_PAGE * ERASE_PAGE
    comparison = stock[overwritten:]
    if len(comparison) < ERASE_PAGE or not any(byte != 0xFF for byte in comparison):
        raise BackupError("stock BTF leaves no adequate non-erased span to verify past the reader")
    return stock, reader, overwritten


def validate_pair(stock_btf, reader_btf, *, reader_bytes=None):
    """Check the exact reader bytes and return the candidate stock software version."""
    if reader_bytes is None:
        reader_bytes = Path(reader_btf).read_bytes()
    verify_reader_build(reader_btf, reader_bytes)
    stock, _, _ = _pair(Path(stock_btf).read_bytes(), reader_bytes)
    return _stock_version(stock)


def _reconstruct(capture, raw_stock, raw_reader, *, version=2):
    stock, reader, overwritten = _pair(raw_stock, raw_reader)
    mcu_app = capture[DUMP_NAME][APP_OFFSET:]
    if mcu_app[:len(reader)] != reader:
        raise BackupError("the MCU dump does not contain the selected reader at the application base")
    if mcu_app[len(reader):overwritten] != b"\xff" * (overwritten - len(reader)):
        raise BackupError("the MCU dump disagrees with the reader's final erased page")
    comparison = stock[overwritten:]
    found = mcu_app[overwritten:len(stock)]
    if comparison != found:
        mismatch = next(index for index, (a, b) in enumerate(zip(comparison, found)) if a != b)
        address = btf.APP_BASE + overwritten + mismatch
        raise BackupError(f"stock BTF does not match the untouched MCU application at {address:#010x}")
    image = stock[:overwritten] + mcu_app[overwritten:]
    packed = btf.pack(image, limit=btf.BOOT_MAX)
    if _decode(packed, "recovery image", btf.BOOT_MAX) != image:
        raise BackupError("packed recovery image differs from reconstructed MCU bytes")
    record = {
        "format": "lodestone-stock-recovery",
        "version": version,
        "method": "vendor BTF for the reader's erased pages; byte-for-byte MCU dump for the remainder",
        "application_base": btf.APP_BASE,
        "replaced_bytes": overwritten,
        "compared_bytes": len(comparison),
        "files": {name: _record(data) for name, data in {
            **capture, STOCK_NAME: raw_stock, READER_NAME: raw_reader, RESTORE_NAME: packed,
        }.items()},
    }
    if version == 2:
        record["stock_software_version"] = _stock_version(stock)
    return packed, record


def _save_new(path, data):
    """Treat the manifest as the final completion record. Never replace backup evidence."""
    try:
        with path.open("xb") as file:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
    except FileExistsError as exc:
        if path.read_bytes() != data:
            raise BackupError(f"{path.name} already exists with different contents") from exc
    if path.read_bytes() != data:
        raise BackupError(f"{path.name}: readback differs from the data written")


def create_backup(directory, stock_btf, reader_btf):
    """Create a restorable bundle once the selected reader has made its verified dump."""
    directory = Path(directory)
    stock, reader = Path(stock_btf).read_bytes(), Path(reader_btf).read_bytes()
    verify_reader_build(reader_btf, reader)
    packed, manifest = _reconstruct(_capture(directory), stock, reader)
    for name, data in ((STOCK_NAME, stock), (READER_NAME, reader), (RESTORE_NAME, packed)):
        _save_new(directory / name, data)
    _save_new(directory / MANIFEST_NAME, (json.dumps(manifest, indent=2) + "\n").encode("utf-8"))
    return restore_path(directory)


def restore_path(directory):
    """Return the recovery file only after rebuilding and comparing all evidence."""
    directory = Path(directory)
    stock = (directory / STOCK_NAME).read_bytes()
    reader = (directory / READER_NAME).read_bytes()
    record = json.loads((directory / MANIFEST_NAME).read_text(encoding="utf-8"))
    if not isinstance(record, dict) or type(record.get("version")) is not int or record["version"] not in (1, 2):
        raise BackupError("unsupported recovery manifest version")
    packed, expected = _reconstruct(_capture(directory), stock, reader, version=record["version"])
    path = directory / RESTORE_NAME
    if record != expected or path.read_bytes() != packed:
        raise BackupError("recovery manifest or image differs from the verified inputs")
    return path


def verify_backup(directory):
    """Problems with the restorable backup. An empty list means it verifies."""
    try:
        restore_path(directory)
    except (OSError, ValueError, TypeError) as exc:
        return [str(exc)]
    return []


if __name__ == "__main__":
    record_reader_build(sys.argv[1])
