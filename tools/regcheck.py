#!/usr/bin/env python3
"""APRS-56.7 (ferrite#566): registers that tasks at different priorities change go through `hal::modify_shared`.

ADC1's CTRL2 and the APB1 and APB2 clock enables (and a UART's enable register, `en_reg`) are changed by the DSP
task (priority 6, the capture), the Radio task (7, the sensors, the tone) and thread mode (the backlight, the
UARTs). A plain `modify` (read, change, write) interrupted by a higher priority's change writes the old value back:
the capture's trigger or its timer's clock undone, APRS deaf until a restart. DAC_CTRL too: the Radio task changes
it for the PA drive (channel 2) and the tone, the DSP task for the transmit audio (channel 1). `modify_shared` holds
interrupts off between the read and the write.

  python3 tools/regcheck.py [TREE]   # "regcheck: ok ..." or the lines to change, exit 1

Fails on, in firmware/src, for these registers (with or without a path before the name, on one line or several):
  - `modify(REG, ..)`
  - `wr(REG, ..)`, with or without an `rd(REG)`: it undoes the bits of the others. Only the write in hal/adc.rs's
    `init_once` that comes before anything else there touches ADC_CTRL2 is left alone
  - another name for one (`const R: u32 = REG;`, `let r = REG;`, `use REG as R`) or a pointer to one: use the name
It also fails when it finds no change through `modify_shared` at all, or no firmware/src.

Not found (it matches text, it is not a Rust parser): the register by its number or as a base and an offset
(`wr(0x4002_101C, ..)`, `modify(DAC, ..)`); a register passed to a helper function as an argument, or bound in a
tuple; a macro that makes the call; a call after a string with `//` in it on the same line.
"""
import pathlib
import re
import sys
from itertools import accumulate

ROOT = pathlib.Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else pathlib.Path(__file__).resolve().parent.parent
SRC = ROOT / "firmware/src"
SHARED = ("ADC_CTRL2", "CRM_APB1EN", "CRM_APB2EN", "DAC_CTRL", "en_reg")
REG = r"(?:[\w\[\]]+(?:::|\.))*(" + "|".join(SHARED) + r")\b"
COMMENT = re.compile(r"//[^\n]*|/\*.*?\*/", re.S)
PLAIN = re.compile(r"(?<!\w)modify\(\s*" + REG)
WRITE = re.compile(r"(?<!\w)wr\(\s*" + REG + r"[^;]*")
ALIAS = re.compile(r"\b(?:const|static|let)\s+(?:mut\s+)?\w+\s*(?::\s*\w+\s*)?=\s*" + REG + r"\s*;|" + REG + r"\s+as\s+[*A-Z]")
SHARED_CALL = re.compile(r"(?<!fn )\bmodify_shared\(")


def findings(code, adc):
    """Where (an offset) `code`, its comments blanked, changes a shared register some other way. `adc`: it is hal/adc.rs."""
    yield from (m.start() for m in PLAIN.finditer(code))
    yield from (m.start() for m in ALIAS.finditer(code))
    for m in WRITE.finditer(code):
        since = max(code.rfind("fn ", 0, m.start()), 0)
        before = code[since : m.start()]
        first = adc and m[1] == "ADC_CTRL2" and before.startswith("fn init_once(")
        braces = list(accumulate({"{": 1, "}": -1}[c] for c in re.findall("[{}]", before)))
        inside = bool(braces) and 0 not in braces
        touched = re.search(r"\bADC_CTRL2\b", before) or re.search(r"\brd\([^;]*\bADC_CTRL2\b", m[0])
        if not (first and inside) or touched:
            yield m.start()


def main():
    if not SRC.is_dir():
        print(f"regcheck: no firmware/src in {ROOT}: nothing was checked")
        return 1
    bad, n = [], 0
    for f in sorted(SRC.rglob("*.rs")):
        text = f.read_text()
        code = COMMENT.sub(lambda m: re.sub(r"[^\n]", " ", m[0]), text)
        n += len(SHARED_CALL.findall(code))
        lines = text.splitlines()
        for i in sorted({code.count("\n", 0, at) for at in findings(code, f == SRC / "hal/adc.rs")}):
            bad.append(f"  {f.relative_to(ROOT)}:{i + 1}: {lines[i].strip()}")
    if bad:
        print("regcheck: shared registers changed with a plain modify (use hal::modify_shared, APRS-56.7):")
        print("\n".join(bad))
        return 1
    if n == 0:
        print("regcheck: 0 changes of shared registers found: modify_shared or the sources have moved, fix this check")
        return 1
    print(f"regcheck: ok ({n} changes of shared registers, each through modify_shared)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
