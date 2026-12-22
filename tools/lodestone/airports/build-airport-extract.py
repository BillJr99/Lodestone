#!/usr/bin/env python3
"""Build the Lodestone Companion US airport frequency extract.

Run by hand when the asset changes. A normal app build does not call this.
It reads a local checkout of davidmegginson/ourairports-data (public domain),
applies the card's step 4 filter, and writes the binary asset plus the text
header fixture. It never fetches; the checkout is pinned by the caller.

Usage:
    build-airport-extract.py CHECKOUT OUTPUT.bin HEADER.txt [PIN]

CHECKOUT is a git checkout of the data repo. PIN is the 40-character commit
that the caller pinned; when it is omitted the checkout's HEAD is used and
printed. When PIN is given and HEAD differs, the script refuses to write.

Binary layout (every integer little-endian, "u32" is unsigned 32 bit):

    magic           4 bytes  b"LSAF"
    version         u32      1
    commit          40 bytes ASCII git commit of the data checkout
    hist_count      u32      number of histogram entries
    hist entries    hist_count times:
        type_len    u8       length of the raw type string in bytes (1..255)
        type        bytes    raw CSV "type" bytes, UTF-8
        count       u32      rows with that type among US airports
    record_count    u32
    records         record_count times:
        ident_len   u8       length of ident
        ident       bytes    ASCII
        name_len    u16      length of name in bytes
        name        bytes    airport name, UTF-8
        lat_e7      i32      latitude in degrees times 1e7, rounded
        lon_e7      i32      longitude in degrees times 1e7, rounded
        freq10      u32      frequency in 10 Hz units (Freq10), rounded
        kind        u8       index into KIND_LIST

The histogram counts every US frequency row, including types the filter drops
and rows of closed or heliport airports. Entries are sorted by the raw type
bytes ascending. The text fixture holds one "commit" line and then the same
pairs as "type<TAB>count", in the same order.

Records are sorted by ident, then freq10, then kind index, so the same input
always produces the same bytes. The whole asset, header included, must be at
most 1,048,576 bytes; above that the script refuses and writes nothing.
"""
import csv
import struct
import subprocess
import sys
from pathlib import Path

MAGIC = b"LSAF"
VERSION = 1
MAX_BYTES = 1_048_576
COMMIT_LEN = 40

KIND_LIST = ["UNIC", "A/D", "APP", "APP/DEP", "CTAF", "CTAF/UNICOM", "AWOS", "ASOS"]
KIND_INDEX = {kind: i for i, kind in enumerate(KIND_LIST)}

# Whole-string, case-insensitive keeps. Each maps to its canonical spelling.
KEEP_EXACT = {
    "unic": "UNIC",
    "a/d": "A/D",
    "app": "APP",
    "app/dep": "APP/DEP",
    "ctaf": "CTAF",
    "ctaf/unicom": "CTAF/UNICOM",
}

DROP_AIRPORT_TYPES = {"closed", "heliport"}
FREQ_MIN_MHZ = 108.0
FREQ_MAX_MHZ = 137.0


def freq10(mhz):
    """Published MHz to 10 Hz units, rounded half up."""
    return int(mhz * 100000.0 + 0.5)


def parse_freq(text):
    """Return the frequency in MHz or None when it does not parse or is out of band."""
    try:
        value = float(text.strip())
    except (TypeError, ValueError):
        return None
    if not (FREQ_MIN_MHZ <= value < FREQ_MAX_MHZ):
        return None
    return value


def kept_kind(raw_type):
    """Return the stored kind for a frequency type, or None to drop the row."""
    text = raw_type.casefold()
    exact = KEEP_EXACT.get(text)
    if exact is not None:
        return exact
    if "asos" in text:
        return "ASOS"
    if "awos" in text:
        return "AWOS"
    return None


def read_us_airports(path):
    """Return US airports by ident: name, lat, lon, type."""
    airports = {}
    with open(path, newline="", encoding="utf-8") as handle:
        for row in csv.DictReader(handle):
            if row["iso_country"] != "US":
                continue
            ident = row["ident"]
            if any(ord(ch) > 127 for ch in ident):
                raise ValueError(f"non-ASCII ident {ident!r}")
            airports[ident] = (
                row["name"],
                float(row["latitude_deg"]),
                float(row["longitude_deg"]),
                row["type"],
            )
    return airports


def build(airports, frequencies_csv):
    """Return the type histogram and the kept records for US airports."""
    histogram = {}
    records = []
    with open(frequencies_csv, newline="", encoding="utf-8") as handle:
        for row in csv.DictReader(handle):
            airport = airports.get(row["airport_ident"])
            if airport is None:
                continue
            raw_type = row["type"]
            histogram[raw_type] = histogram.get(raw_type, 0) + 1
            name, lat, lon, airport_type = airport
            if airport_type.casefold() in DROP_AIRPORT_TYPES:
                continue
            kind = kept_kind(raw_type)
            if kind is None:
                continue
            mhz = parse_freq(row["frequency_mhz"])
            if mhz is None:
                continue
            records.append((row["airport_ident"], name, lat, lon, freq10(mhz), kind))
    records.sort(key=lambda r: (r[0], r[4], KIND_INDEX[r[5]]))
    return histogram, records


def encode_histogram(histogram):
    entries = bytearray()
    for raw_type in sorted(histogram, key=lambda t: t.encode("utf-8")):
        data = raw_type.encode("utf-8")
        if not 1 <= len(data) <= 255:
            raise ValueError(f"type length {len(data)} out of range for {raw_type!r}")
        entries += struct.pack("<B", len(data))
        entries += data
        entries += struct.pack("<I", histogram[raw_type])
    return struct.pack("<I", len(histogram)) + bytes(entries)


def encode_record(ident, name, lat, lon, freq_10, kind):
    ident_bytes = ident.encode("ascii")
    name_bytes = name.encode("utf-8")
    if not 1 <= len(ident_bytes) <= 255:
        raise ValueError(f"ident length {len(ident_bytes)} out of range")
    if len(name_bytes) > 0xFFFF:
        raise ValueError(f"name too long for {ident}")
    return (
        struct.pack("<B", len(ident_bytes))
        + ident_bytes
        + struct.pack("<H", len(name_bytes))
        + name_bytes
        + struct.pack("<ii", int(round(lat * 1e7)), int(round(lon * 1e7)))
        + struct.pack("<I", freq_10)
        + struct.pack("<B", KIND_INDEX[kind])
    )


def encode(pin, histogram, records):
    out = bytearray(MAGIC)
    out += struct.pack("<I", VERSION)
    out += pin.encode("ascii")
    out += encode_histogram(histogram)
    out += struct.pack("<I", len(records))
    for record in records:
        out += encode_record(*record)
    return bytes(out)


def parse_asset(data):
    """Round-trip parse, used by the tests and by main as a self check."""
    if data[:4] != MAGIC:
        raise ValueError("bad magic")
    version, = struct.unpack_from("<I", data, 4)
    if version != VERSION:
        raise ValueError(f"bad version {version}")
    off = 8
    pin = data[off:off + COMMIT_LEN].decode("ascii")
    off += COMMIT_LEN
    hist_count, = struct.unpack_from("<I", data, off)
    off += 4
    histogram = {}
    for _ in range(hist_count):
        length, = struct.unpack_from("<B", data, off)
        off += 1
        raw_type = data[off:off + length].decode("utf-8")
        off += length
        count, = struct.unpack_from("<I", data, off)
        off += 4
        histogram[raw_type] = count
    record_count, = struct.unpack_from("<I", data, off)
    off += 4
    records = []
    for _ in range(record_count):
        ident_len, = struct.unpack_from("<B", data, off)
        off += 1
        ident = data[off:off + ident_len].decode("ascii")
        off += ident_len
        name_len, = struct.unpack_from("<H", data, off)
        off += 2
        name = data[off:off + name_len].decode("utf-8")
        off += name_len
        lat_e7, lon_e7, freq_10 = struct.unpack_from("<iiI", data, off)
        off += 12
        kind_index, = struct.unpack_from("<B", data, off)
        off += 1
        records.append((ident, name, lat_e7 / 1e7, lon_e7 / 1e7, freq_10, KIND_LIST[kind_index]))
    if off != len(data):
        raise ValueError("trailing bytes")
    return pin, histogram, records


def header_text(pin, histogram):
    lines = [f"commit {pin}"]
    for raw_type in sorted(histogram, key=lambda t: t.encode("utf-8")):
        lines.append(f"{raw_type}\t{histogram[raw_type]}")
    return "\n".join(lines) + "\n"


def checkout_head(checkout):
    result = subprocess.run(
        ["git", "-C", str(checkout), "rev-parse", "HEAD"],
        check=True,
        capture_output=True,
        text=True,
    )
    return result.stdout.strip()


def check_pin(head, pin):
    """Refuse anything but a 40-character lowercase hex pin equal to the checkout head."""
    if len(pin) != COMMIT_LEN or any(ch not in "0123456789abcdef" for ch in pin):
        raise ValueError(f"bad pin {pin!r}: need 40 lowercase hex characters")
    if head != pin:
        raise ValueError(f"checkout HEAD {head} is not the pin {pin}")


def write_outputs(pin, histogram, records, asset_path, header_path, max_bytes=MAX_BYTES):
    """Encode, enforce the byte cap, self check, then write both files. Writes nothing on failure."""
    data = encode(pin, histogram, records)
    if len(data) > max_bytes:
        raise ValueError(f"asset is {len(data)} bytes, cap is {max_bytes}")
    parsed_pin, parsed_hist, parsed_records = parse_asset(data)
    if parsed_pin != pin or parsed_hist != histogram or len(parsed_records) != len(records):
        raise ValueError("self check mismatch")
    asset_path = Path(asset_path)
    header_path = Path(header_path)
    asset_path.parent.mkdir(parents=True, exist_ok=True)
    header_path.parent.mkdir(parents=True, exist_ok=True)
    asset_path.write_bytes(data)
    header_path.write_text(header_text(pin, histogram), encoding="utf-8")
    return len(data)


def main(argv):
    args = argv[1:]
    if len(args) not in (3, 4):
        print(__doc__.split("Usage:", 1)[1].split("\n\n", 1)[0].strip(), file=sys.stderr)
        return 2
    checkout, asset_path, header_path = (Path(a) for a in args[:3])
    pin = args[3] if len(args) == 4 else None
    try:
        if pin is None:
            pin = checkout_head(checkout)
        check_pin(checkout_head(checkout), pin)
        airports = read_us_airports(checkout / "airports.csv")
        histogram, records = build(airports, checkout / "airport-frequencies.csv")
        size = write_outputs(pin, histogram, records, asset_path, header_path)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"refusing: {error}", file=sys.stderr)
        return 2
    print(
        f"wrote {asset_path} and {header_path}: pin {pin} records {len(records)} "
        f"bytes {size} types {len(histogram)}"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
