#!/usr/bin/env python3
# Copyright (c) 2026 William Mongan
# SPDX-License-Identifier: MIT
"""Normalize synthetic reference FT4 to a 0.5 s start and add seeded noise."""

import random
import struct
import sys
import wave
from pathlib import Path

SAMPLE_RATE = 12_000
SLOT_SAMPLES = 90_000
LEAD_TO_DROP = 8_760


def normalize(source: Path, seed: int) -> None:
    with wave.open(str(source), "rb") as incoming:
        assert (incoming.getnchannels(), incoming.getsampwidth(), incoming.getframerate()) == (
            1, 2, SAMPLE_RATE
        )
        samples = [value for (value,) in struct.iter_unpack("<h", incoming.readframes(incoming.getnframes()))]
    samples = samples[LEAD_TO_DROP : LEAD_TO_DROP + SLOT_SAMPLES]
    samples.extend([0] * (SLOT_SAMPLES - len(samples)))
    rng = random.Random(seed)
    samples = [max(-32768, min(32767, value + rng.randint(-256, 256))) for value in samples]
    name = source.name.removesuffix(".raw.wav") + ".wav"
    with wave.open(name, "wb") as output:
        output.setparams((1, 2, SAMPLE_RATE, SLOT_SAMPLES, "NONE", "not compressed"))
        output.writeframes(struct.pack(f"<{SLOT_SAMPLES}h", *samples))


if __name__ == "__main__":
    for seed, source in enumerate(sys.argv[1:], start=214):
        normalize(Path(source), seed)
