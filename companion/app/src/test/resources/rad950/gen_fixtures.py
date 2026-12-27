#!/usr/bin/env python3
# Copyright (c) 2026 William Mongan
# SPDX-License-Identifier: MIT
"""Generate the RAD950 audio fixtures from the Section 7 4-FSK synthesizer.

The tone vectors and expected payloads are the radio host decoder's published golden
interoperability vectors (crates/ferrite-core/src/rad950rx.rs tests and sim/tests/rad950.rs).
The host decoder decodes these exact vectors; the Companion decoder must agree.

Usage: python3 gen_fixtures.py   (writes rad950_*.wav beside this script)
"""

import math
import struct
import wave
from pathlib import Path

FS = 24_000
SYM_N = 1_920       # 80 ms
RAMP_N = 240        # 10 ms raised-cosine ramp
SPACING = 50.0
SLOT = 240_000      # 10 s
TAU = 2.0 * math.pi

V1_TONES110 = "03013201020002310130320102223001300302032210012013201100032100130122210200002200030300100130332133331200310230"
V2_TONES110 = "03013231001001021130320112103301303131110303001033201302313312123031210303113301223010100121202231100313310230"


def synth_slot_pcm(tones110, base_hz, start_ms, amp):
    digits = tones110.encode("ascii")
    assert len(digits) == 110
    slot = [0] * SLOT
    start_idx = int(start_ms * FS / 1000 + 0.5)
    phase = 0.0
    prev_freq = base_hz + (digits[0] - ord("0")) * SPACING
    for sym_i, d in enumerate(digits):
        cur_freq = base_hz + (d - ord("0")) * SPACING
        for k in range(SYM_N):
            idx = start_idx + sym_i * SYM_N + k
            if idx >= SLOT:
                break
            if k < RAMP_N:
                w = 0.5 * (1.0 - math.cos(TAU * k / RAMP_N))
                f = prev_freq + (cur_freq - prev_freq) * w
            else:
                f = cur_freq
            phase += TAU * f / FS
            if phase >= TAU:
                phase -= TAU
            env = 0.5 * (1.0 - math.cos(TAU * k / RAMP_N)) if sym_i == 0 and k < RAMP_N else 1.0
            s = int(max(-32000.0, min(32000.0, env * amp * math.sin(phase))))
            slot[idx] = max(-32768, min(32767, slot[idx] + s))
        prev_freq = cur_freq
    return slot


def write_wav(name, samples):
    path = Path(__file__).with_name(name)
    with wave.open(str(path), "wb") as out:
        out.setparams((1, 2, FS, len(samples), "NONE", "not compressed"))
        out.writeframes(struct.pack(f"<{len(samples)}h", *samples))
    print(f"wrote {path} ({len(samples)} samples)")


if __name__ == "__main__":
    write_wav("rad950_v1_10s.wav", synth_slot_pcm(V1_TONES110, 1500.0, 400.0, 9000.0))
    write_wav("rad950_v2_10s.wav", synth_slot_pcm(V2_TONES110, 1275.0, 420.0, 9000.0))
