#!/usr/bin/env python3
"""Convert a CHIRP CSV export into a Lodestone memory file (the `ch` lines tools/loadch.py uploads).

    python3 tools/lodestone/chirp-convert.py IN.csv OUT.txt [--start N]

The CSV column names, tone-mode words and file semantics are CHIRP's documented generic CSV format
(CHIRP, chirp.danplanet.com); this converter is an original implementation from those format facts and
copies no CHIRP code. US band plans only: a row converts only when its receive and transmit frequencies
both lie in the same US amateur band below, its mode is FM or NFM, and every value is exactly
representable on the radio (frequencies to 10 Hz, CTCSS 60.0-260.0 Hz in 0.1 steps, DCS codes of three
octal digits). Anything else is skipped with a printed reason and a count; nothing is rounded, clipped
or guessed. The output is validated with loadch.check_lines before it replaces OUT, and OUT.sha256 is
written next to it as memexport.py writes its sidecar. This tool opens no port and writes no radio:
upload stays with tools/loadch.py and the installer's typed UPLOAD.
"""
import argparse
import csv
import hashlib
import io
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import loadch  # noqa: E402  (its check_lines is the offline grammar check; importing it opens no port)

# US amateur bands (FCC Part 97), in integer 10 Hz as (low, high) with both edges in. A converter row
# needs its receive and transmit frequencies in the same one of these. 60 m is not listed: FM is not a
# permitted emission there, and FM is all this tool converts.
US_BANDS = [
    (180_000, 200_000), (350_000, 400_000), (700_000, 730_000),
    (1_010_000, 1_015_000), (1_400_000, 1_435_000), (1_806_800, 1_816_800), (2_100_000, 2_145_000),
    (2_489_000, 2_499_000), (2_800_000, 2_970_000), (5_000_000, 5_400_000), (14_400_000, 14_800_000),
    (22_200_000, 22_500_000), (42_000_000, 45_000_000), (90_200_000, 92_800_000), (124_000_000, 130_000_000),
]
MAX_CHANNELS = 4000
NAME_MAX = 16
# What the radio itself refuses (chfield.rs check_edit, hf.rs channel_mode_ok, chan.rs): HF channels are
# below 64 MHz, their FM starts at 18 MHz, and they must be simplex; a TX apart from RX stays in 64-1000 MHz.
HF_TOP = 6_400_000
FM_LO = 1_800_000
TX_LO, TX_HI = 6_400_000, 100_000_000
# US sub-bands where FM is not a permitted emission (CW only): 50.0-50.1 and 144.0-144.1 MHz.
CW_ONLY = [(5_000_000, 5_010_000), (14_400_000, 14_410_000)]


class ConvertError(Exception):
    """The file as a whole cannot be converted (nothing is written)."""


def freq10(text):
    """MHz text to integer 10 Hz units, exact: None when parsing cannot land on a whole 10 Hz step.

    Digits beyond the fifth decimal must be zeros (146.520000 is exact; 146.520001 is not): nothing is rounded."""
    t = (text or "").strip()
    if not re.fullmatch(r"[0-9]+(?:\.[0-9]+)?", t):
        return None
    whole, _, frac = t.partition(".")
    if len(frac) > 5 and frac[5:].strip("0"):
        return None
    frac = frac[:5].ljust(5, "0")
    return int(whole) * 100_000 + int(frac)


def mhz5(f10):
    return f"{f10 // 100_000}.{f10 % 100_000:05d}"


def band_of(f10):
    for i, (lo, hi) in enumerate(US_BANDS):
        if lo <= f10 <= hi:
            return i
    return None


def ctcss(text):
    """A CHIRP CTCSS frequency string to tenths of a hertz: None when unrepresentable on the radio."""
    t = (text or "").strip()
    if not re.fullmatch(r"[0-9]+(?:\.[0-9])?", t):
        return None
    whole, _, frac = t.partition(".")
    v = int(whole) * 10 + int(frac or 0)
    return v if 600 <= v <= 2600 else None


def ctcss_word(tenths):
    return "off" if tenths == 0 else f"{tenths // 10}.{tenths % 10}"


def dcs_word(code_text, inverted):
    """A CHIRP DCS code (decimal-looking, read as three octal digits) to the terminal's D023N word.

    One or two digits are zero-padded: a spreadsheet that dropped the leading zero of 023 is exact, not a guess."""
    t = (code_text or "").strip()
    if not re.fullmatch(r"[0-7]{1,3}", t):
        return None
    t = t.zfill(3)
    return f"D{t}{'I' if inverted else 'N'}"


def tone_side(kind, ctcss_text, dcs_text, inverted):
    """One direction of tone signalling as a terminal tone word, or None for a form this tool refuses."""
    if kind == "":
        return "off"
    if kind == "Tone":
        v = ctcss(ctcss_text)
        return None if v is None else ctcss_word(v)
    if kind == "DTCS":
        return dcs_word(dcs_text, inverted)
    return None


def tones(row):
    """The (tx, rx) tone words for one CHIRP row, or a skip reason string."""
    tone = (row.get("Tone") or "").strip()
    pol = (row.get("DtcsPolarity") or "NN").strip().upper()
    if len(pol) != 2 or any(c not in "NR" for c in pol):
        return "DtcsPolarity is not two of N/R"
    tx_inv, rx_inv = pol[0] == "R", pol[1] == "R"
    if tone == "":
        return ("off", "off")
    if tone == "Tone":
        tx = tone_side("Tone", row.get("rToneFreq"), None, False)
        return (tx, "off") if tx else "TX CTCSS tone missing or unsupported"
    if tone == "TSQL":
        both = tone_side("Tone", row.get("cToneFreq"), None, False)
        return (both, both) if both else "CTCSS tone missing or unsupported"
    if tone == "DTCS":
        tx = tone_side("DTCS", None, row.get("DtcsCode"), tx_inv)
        rx = tone_side("DTCS", None, row.get("DtcsCode"), rx_inv)
        return (tx, rx) if tx and rx else "DCS code missing or not three octal digits"
    if tone == "Cross":
        cross = (row.get("CrossMode") or "").strip()
        if "->" not in cross:
            return f"CrossMode {cross!r} not understood"
        tx_kind, rx_kind = (part.strip() for part in cross.split("->", 1))
        tx = tone_side(tx_kind, row.get("rToneFreq"), row.get("DtcsCode"), tx_inv)
        rx = tone_side(rx_kind, row.get("cToneFreq"), row.get("RxDtcsCode") or row.get("DtcsCode"), rx_inv)
        return (tx, rx) if tx and rx else f"CrossMode {cross!r} tones missing or unsupported"
    return f"Tone mode {tone!r} not understood"


def clean_name(text):
    """Printable ASCII, at most the radio's 16 name bytes; quoting in the emitted line escapes " and \\.

    Returns (cleaned, original) so the caller can report an altered name instead of changing it silently."""
    orig = " ".join((text or "").strip().split())
    out = "".join(c if 32 <= ord(c) <= 126 else " " for c in orig)
    return " ".join(out.split())[:NAME_MAX].rstrip(), orig


def quote_name(name):
    return '"' + name.replace("\\", "\\\\").replace('"', '\\"') + '"'


def convert_row(row):
    """One CHIRP row (dict by header) to a fields dict, or a skip-reason string.

    Mirrors what the radio's own channel check refuses (chfield.rs check_edit, hf.rs channel_mode_ok) so
    the upload never stops part way through a file: every emitted channel is one the radio accepts."""
    if all(not (v or "").strip() for v in row.values()):
        return "empty row"
    if not (row.get("Location") or "").strip():
        return "no Location"
    rx = freq10(row.get("Frequency"))
    if rx is None:
        return "Frequency missing or not exact to 10 Hz"
    duplex = (row.get("Duplex") or "").strip()
    offset = freq10(row.get("Offset")) if (row.get("Offset") or "").strip() else None
    rx_only = False
    if duplex == "":
        tx, split = rx, False
    elif duplex == "off":
        # CHIRP's TX-inhibited memory: emit the terminal's rxonly flag, never a transmit-enabled simplex row.
        tx, split, rx_only = rx, False, True
    elif duplex in ("+", "-"):
        if offset is None or offset <= 0:
            return f"Duplex {duplex} without a usable Offset"
        tx, split = (rx + offset if duplex == "+" else rx - offset), False
    elif duplex == "split":
        if offset is None:
            return "split without a transmit frequency in Offset"
        tx, split = offset, True
    else:
        return f"Duplex {duplex!r} not understood"
    brx, btx = band_of(rx), band_of(tx)
    if brx is None or btx is None or brx != btx:
        return "receive or transmit frequency outside the same US amateur band"
    mode = (row.get("Mode") or "").strip().upper()
    if mode not in ("FM", "NFM"):
        return f"mode {mode or '(blank)'!r} is not FM or NFM"
    if not rx_only and any(lo <= tx < hi for lo, hi in CW_ONLY):
        return "transmit frequency in a CW-only sub-band: no FM privilege there"
    if rx < HF_TOP:
        if rx < FM_LO:
            return "FM below 18 MHz: the radio refuses FM there"
        if tx != rx:
            return "HF channels must be simplex: the radio refuses offsets and splits below 64 MHz"
    elif (split or tx != rx) and not TX_LO <= tx < TX_HI:
        return "transmit frequency outside 64-1000 MHz: the radio refuses it"
    t = tones(row)
    if isinstance(t, str):
        return t
    name, name_orig = clean_name(row.get("Name"))
    skip_word = (row.get("Skip") or "").strip().upper()
    if skip_word and skip_word not in ("S", "P"):
        return f"Skip {skip_word!r} is not S or P"
    return {
        "rx": rx, "tx": tx, "split": split, "mode": mode, "rxonly": rx_only,
        "txtone": t[0], "rxtone": t[1],
        "name": name, "name_orig": None if name == name_orig else name_orig,
        "skip": skip_word == "S", "priority": skip_word == "P",
    }


def ch_line(num, f):
    name = quote_name(f["name"])
    parts = [f"ch {num} {name} {mhz5(f['rx'])}"]
    if f["split"]:
        parts.append("offset=split")
        parts.append(f"tx={mhz5(f['tx'])}")
    elif f["tx"] == f["rx"]:
        parts.append("offset=simplex")
    else:
        d = f["tx"] - f["rx"]
        parts.append(f"offset={'+' if d > 0 else '-'}{mhz5(abs(d))}")
    parts.append(f"mode={f['mode']}")
    if f["txtone"] == f["rxtone"]:
        parts.append(f"tone={f['txtone']}")
    else:
        parts.append(f"txtone={f['txtone']}")
        parts.append(f"rxtone={f['rxtone']}")
    if f["skip"]:
        parts.append("skip")
    if f["rxonly"]:
        parts.append("rxonly")
    if f["priority"]:
        parts.append("priority")
    return " ".join(parts)


def convert(text, start=1, source_name="CHIRP CSV"):
    """CHIRP CSV text to (memory file text, report lines). Raises ConvertError when nothing may be written."""
    if not (1 <= start <= MAX_CHANNELS):
        raise ConvertError(f"--start {start} is outside 1 to {MAX_CHANNELS}")
    reader = csv.reader(io.StringIO(text.lstrip("\ufeff")))
    try:
        rows = list(reader)
    except csv.Error as e:
        raise ConvertError(f"the CSV could not be parsed ({e})")
    if not rows:
        raise ConvertError("the file is empty")
    header = [h.strip() for h in rows[0]]
    lowered = [h.lower() for h in header]
    if len(set(h for h in lowered if h)) != len([h for h in lowered if h]):
        raise ConvertError("the header row has a duplicate column name")
    index = {name: i for i, name in enumerate(lowered) if name}
    missing = [c for c in ("frequency", "location") if c not in index]
    if missing:
        raise ConvertError(f"no {missing[0].capitalize()} column: not a CHIRP CSV export this tool reads")
    lines = [
        "# Lodestone memory file converted from a CHIRP CSV export by tools/lodestone/chirp-convert.py",
        f"# Source: {source_name}. US amateur bands only; skipped rows are listed by the converter, not here.",
    ]
    report, notes, accepted, skipped = [], [], 0, 0
    for no, raw in enumerate(rows[1:], 2):
        if not any(c.strip() for c in raw):
            continue
        by_lower = {header[i].lower(): (raw[i] if i < len(raw) else "") for i in range(len(header)) if header[i]}
        row = {k: by_lower.get(k.lower(), "") for k in
               ("Location", "Name", "Frequency", "Duplex", "Offset", "Tone", "rToneFreq", "cToneFreq",
                "DtcsCode", "DtcsPolarity", "RxDtcsCode", "CrossMode", "Mode", "Skip")}
        got = convert_row(row)
        if isinstance(got, str):
            report.append(f"line {no}: skipped ({got})")
            skipped += 1
            continue
        num = start + accepted
        if num > MAX_CHANNELS:
            raise ConvertError(f"more accepted rows than channels from --start {start} (channel {MAX_CHANNELS} is the last)")
        lines.append(ch_line(num, got))
        accepted += 1
        if got["name_orig"]:
            notes.append(f"line {no}: name altered ({got['name_orig']!r} -> {got['name']!r})")
    if not accepted:
        raise ConvertError("no row converted; nothing written. " + "; ".join(report[:5]))
    report.extend(notes)
    report.append(f"{accepted} channel(s) converted from channel {start}, {skipped} row(s) skipped")
    return "\n".join(lines) + "\n", report


def convert_file(src, dst, start=1):
    """Convert src (a CHIRP CSV path) to the memory file dst with its .sha256 sidecar; returns report lines."""
    try:
        with open(src, encoding="utf-8-sig") as f:
            text = f.read()
    except UnicodeDecodeError:
        raise ConvertError(f"{src} is not UTF-8 text (Excel's cp1252?): re-save the export from CHIRP"
                           " as 'CSV UTF-8' and try again")
    out, report = convert(text, start=start, source_name=os.path.basename(src))
    tmp = dst + ".tmp"
    with open(tmp, "w", encoding="utf-8", newline="\n") as f:
        f.write(out)
    problems = loadch.check_lines(tmp)
    if problems:
        os.unlink(tmp)
        raise ConvertError("the converted file failed the memory-file check: " + "; ".join(problems))
    os.replace(tmp, dst)
    digest = hashlib.sha256(out.encode("utf-8")).hexdigest()
    with open(dst + ".sha256", "w", encoding="utf-8", newline="\n") as f:
        f.write(f"{digest}  {os.path.basename(dst)}\n")
    return report


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("src", help="the CHIRP CSV export")
    ap.add_argument("dst", help="the Lodestone memory file to write")
    ap.add_argument("--start", type=int, default=1, help="first Lodestone channel number (default 1)")
    a = ap.parse_args(argv)
    try:
        report = convert_file(a.src, a.dst, start=a.start)
    except (ConvertError, OSError, UnicodeDecodeError) as e:
        print(f"chirp-convert: {e}", file=sys.stderr)
        return 2
    for line in report:
        print(line)
    print(f"wrote {a.dst} (+ {a.dst}.sha256); upload with tools/loadch.py or the installer's step 6")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
