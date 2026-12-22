#!/usr/bin/env python3
"""Generate the ACARS audio fixtures for the Companion decoder.

The frames carry the ACARS field layout and the CRC-16/KERMIT check (the radio's own decoder was
removed in size-cut slice 24), and the burst is the one the Companion decoder is written to
receive: the pre-key's ones, `+`, `*`, SYN, SYN, SOH, the frame, DEL, as MSK at
2400 bit/s on 1200 and 2400 Hz, at 24 kHz.

The Companion test reads the WAV and feeds it through the Kotlin decoder. Nothing here is a
recording of the air; the audio is synthetic and carries no real traffic.

Usage: python3 gen_fixtures.py [OUT_DIR]   (default: beside this script)
"""

import math
import struct
import sys
import wave
from pathlib import Path

FS = 24_000
BITS_PER_SEC = 2_400
SAMPLES_PER_BIT = FS // BITS_PER_SEC
PREKEY_BYTES = 16
TAIL_BYTES = 8

SOH, STX, ETX, DEL, SYN, NAK = 0x01, 0x02, 0x03, 0x7F, 0x16, 0x15
HEAD = 12
TEXT_MAX = 220

# The frames the fixtures carry: (name, fields). A downlink with text, a ground uplink with
# none, and the longest text a block holds.
FRAMES = [
    ("acars_downlink", dict(mode=ord("2"), reg=b".C-FTJO", ack=NAK, label=b"H1", block=ord("1"),
                            msgno=b"M01A", flight=b"AC0123", text=b"HELLO FERRITE 0123456789")),
    ("acars_uplink", dict(mode=ord("2"), reg=b"N123AB", ack=NAK, label=b"Q0", block=ord("A"),
                          msgno=b"", flight=b"", text=b"")),
    ("acars_longest", dict(mode=ord("2"), reg=b".C-FTJO", ack=NAK, label=b"H1", block=ord("2"),
                           msgno=b"M01B", flight=b"AC0123",
                           text=bytes((ord("A") + i % 26) for i in range(TEXT_MAX - 10)))),
]


def crc16(data):
    """CRC-16/KERMIT (reflected 0x8408, init 0, no final xor), as the radio used to compute it (ACARS CRC-16/KERMIT)."""
    c = 0
    for b in data:
        c ^= b
        for _ in range(8):
            c = (c >> 1) ^ 0x8408 if c & 1 else c >> 1
    return c


def with_parity(c):
    c &= 0x7F
    return c | 0x80 if bin(c).count("1") % 2 == 0 else c


def encode(f):
    """The frame after SOH, as sent (parity, CRC, DEL); the ACARS frame layout."""
    body = f["msgno"] + f["flight"] + f["text"]
    has_text = len(body) > 0
    out = bytearray()

    def put(c):
        out.append(with_parity(c))

    put(f["mode"])
    reg = f["reg"][:7]
    for _ in range(7 - len(reg)):
        put(ord("."))
    for c in reg:
        put(c)
    put(f["ack"])
    put(f["label"][0])
    put(f["label"][1])
    put(f["block"])
    if has_text:
        put(STX)
        for c in body:
            put(c)
    put(ETX)
    crc = crc16(bytes(out))
    out += bytes([crc & 0xFF, crc >> 8, DEL])
    return bytes(out)


def tones(frame, prekey=PREKEY_BYTES):
    """The burst as tone decisions (True: 1200 Hz), ACARS's MSK: a change of data
    bit is 2400 Hz, so a steady data bit holds 1200 Hz."""
    data = bytes([0xFF] * prekey) + bytes([with_parity(ord("+")), with_parity(ord("*")), SYN, SYN, SOH]) \
        + frame + bytes([0xFF] * TAIL_BYTES)
    out = []
    prev = True
    for b in data:
        for i in range(8):
            d = (b >> i) & 1 != 0
            out.append(d == prev)
            prev = d
    return out


def audio(bits, amp=12_000.0):
    """Continuous-phase MSK at 24 kHz: 1200 Hz for a 0 bit, 2400 Hz for a 1."""
    pad = FS // 20
    out = [0] * pad
    phase = 0.0
    for i in range(len(bits) * SAMPLES_PER_BIT):
        freq = 2400.0 if bits[i // SAMPLES_PER_BIT] else 1200.0
        phase += 2.0 * math.pi * freq / FS
        out.append(int(amp * math.sin(phase)))
    out += [0] * pad
    return out


def write_wav(path, samples):
    with wave.open(str(path), "wb") as out:
        out.setparams((1, 2, FS, len(samples), "NONE", "not compressed"))
        out.writeframes(struct.pack(f"<{len(samples)}h", *samples))


def main():
    out_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).parent
    for name, fields in FRAMES:
        frame = encode(fields)
        samples = audio(tones(frame))
        path = out_dir / f"{name}.wav"
        write_wav(path, samples)
        print(f"{path.name}: {len(frame)} frame bytes, {len(samples)} samples")


if __name__ == "__main__":
    main()
